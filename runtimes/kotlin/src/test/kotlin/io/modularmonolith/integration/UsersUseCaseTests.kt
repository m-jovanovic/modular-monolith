package io.modularmonolith.integration

import io.modularmonolith.common.AppConfig
import io.modularmonolith.common.auth.ExternalIdentity
import io.modularmonolith.common.auth.LocalTokens
import io.modularmonolith.common.auth.PasswordHasher
import io.modularmonolith.common.auth.PermissionCache
import io.modularmonolith.common.database.Paging
import io.modularmonolith.common.database.SchemaMigrations
import io.modularmonolith.common.domain.DomainError
import io.modularmonolith.common.domain.Done
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.eventbus.InMemoryEventBus
import io.modularmonolith.common.eventbus.SubscriptionDispatcher
import io.modularmonolith.common.eventbus.Subscriptions
import io.modularmonolith.common.inbox.Inbox
import io.modularmonolith.common.modules.ModuleServices
import io.modularmonolith.common.outbox.Outbox
import io.modularmonolith.common.outbox.WakeupSignal
import io.modularmonolith.modules.users.UsersModule
import io.modularmonolith.modules.users.UsersSecurity
import io.modularmonolith.modules.users.contracts.UserProfileUpdatedIntegrationEvent
import io.modularmonolith.modules.users.contracts.UserRegisteredIntegrationEvent
import io.modularmonolith.modules.users.database.PermissionQueries
import io.modularmonolith.modules.users.database.UserQueries
import io.modularmonolith.modules.users.database.UsersDb
import io.modularmonolith.modules.users.domain.Role
import io.modularmonolith.modules.users.domain.UserErrors
import io.modularmonolith.modules.users.features.ChangeUserRole
import io.modularmonolith.modules.users.features.ChangeUserStatus
import io.modularmonolith.modules.users.features.CreateFirstAdmin
import io.modularmonolith.modules.users.features.LoginUser
import io.modularmonolith.modules.users.features.ProvisionExternalUser
import io.modularmonolith.modules.users.features.RegisterUser
import io.modularmonolith.modules.users.features.UpdateUserProfile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private const val PASSWORD = "Passw0rd!x"

/** The use cases of the Users module against PostgreSQL, with the races they guard against. */
@NeedsPostgres
class UsersUseCaseTests {
    private val test = TestDatabase()
    private val database = test.database
    private val db = UsersDb(database, Outbox("users", database, WakeupSignal()))
    private val queries = UserQueries(database)
    private val permissions = PermissionQueries(database)
    private val passwords = PasswordHasher()
    private val config = AppConfig(mapOf("DATABASE_URL" to test.url, "ASPNETCORE_ENVIRONMENT" to "Development"))
    private val tokens = LocalTokens(config.jwt)
    private val cache = PermissionCache()

    private val register = RegisterUser(db, passwords, Clock.System)
    private val login = LoginUser(queries, tokens, passwords::verifyForLogin)
    private val profile = UpdateUserProfile(db, Clock.System)
    private val changeRole = ChangeUserRole(db, cache)
    private val changeStatus = ChangeUserStatus(db, cache)
    private val firstAdmin = CreateFirstAdmin(db, permissions, register, passwords)
    private val provision = ProvisionExternalUser(db, permissions, Clock.System)

    init {
        runBlocking { SchemaMigrations(database).apply("users") }
    }

    @AfterTest
    fun close() {
        passwords.close()
        test.close()
    }

    private fun command(email: String, password: String = PASSWORD) =
        RegisterUser.Command(email, password, "First", "Last")

    private suspend fun registered(email: String, role: Role = Role.Customer): Uuid =
        value(register.handle(command(email), role))

    private fun <T> value(result: Result<T>): T = assertIs<Ok<T>>(result).value

    private fun codes(result: Result<*>) = assertIs<DomainError.Validation>(result).errors.map { it.code }

    private fun identity(id: String, email: String, isFirstAdmin: Boolean = false) =
        ExternalIdentity(id, email, "Ext", "User", isFirstAdmin)

    private suspend fun roles(id: Uuid) = assertNotNull(queries.user(id)).roles

    private suspend fun outboxTypes() =
        database.query("SELECT type FROM users.outbox_messages ORDER BY occurred_on_utc") { it.string("type") }

    /** Makes [action] run into what [competing] wrote but has not committed yet, then commits it. */
    private suspend fun <T> CoroutineScope.whileUncommitted(
        competing: suspend () -> Unit, action: suspend () -> T,
    ): T {
        val written = CompletableDeferred<Unit>()
        val commit = CompletableDeferred<Unit>()
        val other = async(Dispatchers.Default) {
            database.transaction {
                competing()
                written.complete(Unit)
                commit.await()
            }
        }
        written.await()
        val pending: Deferred<T> = async(Dispatchers.Default) { action() }
        withTimeout(10.seconds) { while (!isWaitingForLock()) delay(20) }
        commit.complete(Unit)
        other.await()
        return pending.await()
    }

    private suspend fun isWaitingForLock() = database.isTrue(
        """
        SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_stat_activity
                       WHERE datname = current_database() AND wait_event_type = 'Lock')
        """,
    )

    private suspend fun insertRaw(email: String, identityId: String) {
        database.execute(
            """
            INSERT INTO users.users (id, email, first_name, last_name, identity_id, is_active, created_at_utc)
            VALUES (?, ?, 'Race', 'Race', ?, true, now())
            """,
            Uuid.random(), email, identityId,
        )
    }

    @Test
    fun `registration validates every field and stores a customer with an Argon2id hash`() = runBlocking {
        assertEquals(
            listOf("Email.NotEmpty", "Password.NotEmpty", "FirstName.NotEmpty", "LastName.NotEmpty"),
            codes(register.handle(RegisterUser.Command())),
        )
        val long = "x".repeat(101)
        assertEquals(
            listOf("Email.InvalidFormat", "Password.MinLength", "FirstName.MaxLength", "LastName.MaxLength"),
            codes(register.handle(RegisterUser.Command("nope", "short", long, long))),
        )
        assertEquals(
            listOf("Email.MaxLength", "Password.MaxLength"),
            codes(register.handle(RegisterUser.Command("e".repeat(250) + "@x.io.more", "p".repeat(129), "a", "b"))),
        )

        val id = value(register.handle(command("  New@Example.com ")))
        val user = assertNotNull(queries.user(id))
        assertEquals("new@example.com", user.email)
        assertEquals(listOf("Customer"), user.roles)
        assertTrue(assertNotNull(db.userByEmail("new@example.com")?.passwordHash).startsWith("\$argon2id\$"))
        assertEquals(listOf("UserRegisteredDomainEvent.v1"), outboxTypes())
        assertEquals(UserErrors.emailAlreadyInUse, register.handle(command("NEW@example.com")))
    }

    @Test
    fun `a registration that loses the race for an email is a conflict`() = runBlocking {
        val result = whileUncommitted({ insertRaw("taken@example.com", "other") }) {
            register.handle(command("taken@example.com"))
        }
        assertEquals(UserErrors.emailAlreadyInUse, result)
        assertTrue(outboxTypes().isEmpty())
    }

    @Test
    fun `login returns a token with sorted roles and permissions, and refuses everything else alike`() = runBlocking {
        val id = registered("a@example.com", Role.CatalogManager)
        val response = value(login.handle(LoginUser.Command(" A@example.com", PASSWORD)))
        assertEquals(id, response.userId)
        assertEquals(listOf("CatalogManager"), response.roles)
        assertEquals(response.permissions.sorted(), response.permissions)
        assertContains(response.permissions, "catalog:modify")
        assertEquals(id.toString(), assertNotNull(tokens.verify(response.accessToken)).identityId)

        assertEquals(listOf("Email.NotEmpty", "Password.NotEmpty"), codes(login.handle(LoginUser.Command())))
        assertEquals(listOf("Email.InvalidFormat"), codes(login.handle(LoginUser.Command("nope", "x"))))
        val wrong = login.handle(LoginUser.Command("a@example.com", "Wrong!Pass"))
        assertEquals(UserErrors.invalidCredentials, wrong)
        assertEquals(UserErrors.invalidCredentials, login.handle(LoginUser.Command("ghost@example.com", PASSWORD)))
        value(provision.handle(identity("oidc:1", "external@example.com")))
        assertEquals(UserErrors.invalidCredentials, login.handle(LoginUser.Command("external@example.com", PASSWORD)))

        assertEquals(Done, changeStatus.handle(id, ChangeUserStatus.Command(false)))
        assertEquals(UserErrors.deactivated, login.handle(LoginUser.Command("a@example.com", PASSWORD)))
        // A wrong password must not reveal that the account exists and is deactivated.
        assertEquals(UserErrors.invalidCredentials, login.handle(LoginUser.Command("a@example.com", "Wrong!Pass")))
    }

    @Test
    fun loginUsesTheProfileCommittedDuringPasswordVerification() = runBlocking {
        val id = registered("change@example.com")
        val command = LoginUser.Command("change@example.com", PASSWORD)
        suspend fun duringVerification(change: suspend () -> Unit) = LoginUser(queries, tokens) { password, hash ->
            assertTrue(passwords.verifyForLogin(password, hash))
            change()
            true
        }.handle(command)

        val changed = value(duringVerification {
            assertEquals(Done, changeRole.handle(id, ChangeUserRole.Command("CatalogManager")))
        })
        assertEquals(listOf("CatalogManager"), changed.roles)
        assertEquals(changed.roles, com.nimbusds.jwt.SignedJWT.parse(changed.accessToken).jwtClaimsSet.getStringListClaim("roles"))
        assertContains(changed.permissions, "catalog:modify")

        val noGrants = value(duringVerification {
            // A custom role is a single name, even if one part happens to match a built-in role.
            database.execute("INSERT INTO users.roles (name) VALUES ('Auditor,Admin')")
            database.execute("UPDATE users.user_roles SET role_name = 'Auditor,Admin' WHERE user_id = ?", id)
        })
        assertTrue(noGrants.roles.isEmpty())
        assertTrue(noGrants.permissions.isEmpty())
        val deactivated = duringVerification {
            assertEquals(Done, changeStatus.handle(id, ChangeUserStatus.Command(false)))
        }
        assertEquals(UserErrors.deactivated, deactivated)
    }

    @Test
    fun `a profile update raises an event only when something changes`() = runBlocking {
        val id = registered("p@example.com")
        assertEquals(
            listOf("FirstName.NotEmpty", "LastName.MaxLength"),
            codes(profile.handle(id, UpdateUserProfile.Command("", "b".repeat(101)))),
        )
        val missing = Uuid.random()
        assertEquals(UserErrors.notFound(missing), profile.handle(missing, UpdateUserProfile.Command("a", "b")))
        assertEquals(Done, profile.handle(id, UpdateUserProfile.Command(" First ", "Last")))
        assertEquals(1, outboxTypes().size)
        assertEquals(Done, profile.handle(id, UpdateUserProfile.Command("Augusta", "King")))
        assertEquals("Augusta", assertNotNull(queries.user(id)).firstName)
        assertEquals("UserProfileUpdatedDomainEvent.v1", outboxTypes().last())
    }

    @Test
    fun `a profile update that waits for the user keeps a role change made meanwhile`() = runBlocking {
        val id = registered("race@example.com")
        val result = whileUncommitted({
            val user = assertNotNull(db.lockUser(id))
            user.setSingleRole(Role.WarehouseOperator)
            db.replaceRoles(user)
        }) { profile.handle(id, UpdateUserProfile.Command("Renamed", "Last")) }
        assertEquals(Done, result)
        assertEquals(listOf("WarehouseOperator"), roles(id))
    }

    @Test
    fun `a role change validates, replaces the role and drops the cached permissions`() = runBlocking {
        val admin = registered("admin@example.com", Role.Admin)
        val id = registered("u@example.com")
        assertEquals(listOf("RoleName.NotEmpty"), codes(changeRole.handle(id, ChangeUserRole.Command())))
        assertEquals(listOf("RoleName.MaxLength"), codes(changeRole.handle(id, ChangeUserRole.Command("r".repeat(51)))))
        assertEquals(listOf("UserId.NotEmpty"), codes(changeRole.handle(Uuid.NIL, ChangeUserRole.Command("Admin"))))
        assertEquals(UserErrors.invalidRole("admin"), changeRole.handle(id, ChangeUserRole.Command("admin")))
        val missing = Uuid.random()
        assertEquals(UserErrors.notFound(missing), changeRole.handle(missing, ChangeUserRole.Command("Customer")))
        assertEquals(UserErrors.lastAdministrator, changeRole.handle(admin, ChangeUserRole.Command("Customer")))
        assertEquals(Done, changeRole.handle(admin, ChangeUserRole.Command("Admin")))

        val identityId = id.toString()
        val before = cache.getOrLoad(identityId) { permissions.permissionsOf(identityId) }
        assertTrue("users:modify" !in assertNotNull(before).permissions)
        assertEquals(Done, changeRole.handle(id, ChangeUserRole.Command(" Admin ")))
        val after = cache.getOrLoad(identityId) { permissions.permissionsOf(identityId) }
        assertContains(assertNotNull(after).permissions, "users:modify")
        assertEquals(listOf("Admin"), roles(id))
        assertEquals(Done, changeRole.handle(admin, ChangeUserRole.Command("Customer")))
    }

    @Test
    fun `a status change keeps one active administrator`() = runBlocking {
        val admin = registered("admin@example.com", Role.Admin)
        val second = registered("second@example.com")
        assertEquals(listOf("IsActive.NotEmpty"), codes(changeStatus.handle(second, ChangeUserStatus.Command())))
        val missing = Uuid.random()
        assertEquals(UserErrors.notFound(missing), changeStatus.handle(missing, ChangeUserStatus.Command(false)))
        assertEquals(UserErrors.lastAdministrator, changeStatus.handle(admin, ChangeUserStatus.Command(false)))

        val identityId = second.toString()
        assertNotNull(cache.getOrLoad(identityId) { permissions.permissionsOf(identityId) })
        assertEquals(Done, changeStatus.handle(second, ChangeUserStatus.Command(false)))
        assertNull(cache.getOrLoad(identityId) { permissions.permissionsOf(identityId) })
        assertEquals(Done, changeStatus.handle(second, ChangeUserStatus.Command(false)))

        // A deactivated administrator does not count as one that remains.
        assertEquals(Done, changeRole.handle(second, ChangeUserRole.Command("Admin")))
        assertEquals(UserErrors.lastAdministrator, changeStatus.handle(admin, ChangeUserStatus.Command(false)))
        assertEquals(UserErrors.lastAdministrator, changeRole.handle(admin, ChangeUserRole.Command("Customer")))
        assertEquals(Done, changeStatus.handle(second, ChangeUserStatus.Command(true)))
        assertEquals(Done, changeStatus.handle(admin, ChangeUserStatus.Command(false)))
    }

    @Test
    fun `two administrators who remove each other at once leave one`() = runBlocking {
        val first = registered("one@example.com", Role.Admin)
        val second = registered("two@example.com", Role.Admin)
        repeat(10) { round ->
            suspend fun remove(id: Uuid) = if (round % 2 == 0) {
                changeStatus.handle(id, ChangeUserStatus.Command(false))
            } else {
                changeRole.handle(id, ChangeUserRole.Command("Customer"))
            }
            val outcomes = coroutineScope {
                listOf(async(Dispatchers.Default) { remove(first) }, async(Dispatchers.Default) { remove(second) })
                    .map { it.await() }
            }
            assertEquals(1, outcomes.count { it == Done }, "round $round: $outcomes")
            assertContains(outcomes, UserErrors.lastAdministrator)
            for (id in listOf(first, second)) {
                changeStatus.handle(id, ChangeUserStatus.Command(true))
                changeRole.handle(id, ChangeUserRole.Command("Admin"))
            }
        }
    }

    @Test
    fun `users are listed newest first, a page at a time`() = runBlocking {
        val ids = listOf("1@x.io", "2@x.io", "3@x.io").map { registered(it) }
        val page = queries.users(Paging.of(1, 2))
        assertEquals(ids.reversed().take(2), page.items.map { it.id })
        assertEquals(3 to true, page.totalCount to page.hasNextPage)
        val past = queries.users(Paging.of(5, 2))
        assertTrue(past.items.isEmpty())
        assertEquals(3 to true, past.totalCount to past.hasPreviousPage)
    }

    @Test
    fun `the configured account becomes administrator only while there is none`() = runBlocking {
        val squatter = registered("squatter@example.com")
        val ada = registered("ada@example.com")
        assertEquals(UserErrors.firstAdminEmailTaken, firstAdmin.handle("squatter@example.com", "Owner!Passw0rd"))
        assertEquals(listOf("Password.MinLength"), codes(firstAdmin.handle("owner@example.com", "short")))
        value(provision.handle(identity("oidc:1", "external@example.com")))
        assertEquals(UserErrors.firstAdminEmailTaken, firstAdmin.handle("external@example.com", PASSWORD))
        assertEquals(Done, changeStatus.handle(squatter, ChangeUserStatus.Command(false)))
        assertEquals(UserErrors.firstAdminEmailTaken, firstAdmin.handle("squatter@example.com", PASSWORD))
        // Startup only logs a refusal.
        firstAdmin.ensure("squatter@example.com", PASSWORD)
        firstAdmin.ensure("owner@example.com", "short")
        assertTrue(!permissions.adminExists())

        assertEquals(Ok(true), firstAdmin.handle(" ADA@example.com ", PASSWORD))
        assertEquals(listOf("Admin"), roles(ada))
        assertEquals(Ok(false), firstAdmin.handle("owner@example.com", PASSWORD))
        firstAdmin.ensure("owner@example.com", PASSWORD)
        assertNull(db.userByEmail("owner@example.com"))
    }

    @Test
    fun `the first administrator is registered when the email is free`() = runBlocking {
        firstAdmin.ensure("owner@example.com", PASSWORD)
        val owner = assertNotNull(db.userByEmail("owner@example.com"))
        assertEquals(setOf(Role.Admin), owner.roles)
        assertEquals("First" to "Administrator", owner.firstName to owner.lastName)
        assertEquals(listOf("UserRegisteredDomainEvent.v1"), outboxTypes())
    }

    @Test
    fun `an external identity is provisioned once and never linked by email`() = runBlocking {
        val id = value(provision.handle(identity("oidc:a", "Ext@Example.com")))
        assertEquals(id, value(provision.handle(identity(" oidc:a ", "changed@example.com"))))
        assertEquals("ext@example.com", assertNotNull(queries.user(id)).email)
        assertEquals(listOf("Customer"), roles(id))
        assertEquals(UserErrors.emailAlreadyInUse, provision.handle(identity("oidc:b", "ext@example.com")))
        assertEquals(
            listOf("IdentityId.MaxLength", "Email.NotEmpty"),
            codes(provision.handle(identity("o".repeat(129), " "))),
        )
    }

    @Test
    fun `the configured subject becomes administrator only while there is none`() = runBlocking {
        val known = value(provision.handle(identity("oidc:known", "known@example.com")))
        value(provision.handle(identity("oidc:known", "known@example.com", isFirstAdmin = true)))
        assertEquals(listOf("Admin"), roles(known))
        val late = value(provision.handle(identity("oidc:late", "late@example.com", isFirstAdmin = true)))
        assertEquals(listOf("Customer"), roles(late))

        database.execute("UPDATE users.users SET is_active = false")
        value(provision.handle(identity("oidc:late", "late@example.com", isFirstAdmin = true)))
        assertEquals(listOf("Customer"), roles(late), "a deactivated account is not promoted")
        val owner = value(provision.handle(identity("oidc:owner", "owner@example.com", isFirstAdmin = true)))
        assertEquals(listOf("Admin"), roles(owner))
    }

    @Test
    fun `concurrent first sign-ins resolve to the account that won`() = runBlocking {
        val same = whileUncommitted({ insertRaw("first@example.com", "oidc:same") }) {
            provision.handle(identity("oidc:same", "first@example.com"))
        }
        assertEquals(db.userByIdentity("oidc:same")?.id, value(same))
        val other = whileUncommitted({ insertRaw("taken@example.com", "oidc:owner") }) {
            provision.handle(identity("oidc:other", "taken@example.com"))
        }
        assertEquals(UserErrors.emailAlreadyInUse, other)
    }

    @Test
    fun `the module seeds, provisions and publishes what it saved`() = runBlocking {
        val subscriptions = Subscriptions()
        val bus = InMemoryEventBus(subscriptions, SubscriptionDispatcher(config.eventBus), config.eventBus)
        val module = UsersModule(
            ModuleServices(config, database, bus, subscriptions), UsersSecurity(tokens, passwords, cache),
        )
        val inbox = Inbox("users", database, subscriptions)
        val registrations = mutableListOf<UserRegisteredIntegrationEvent>()
        val updates = mutableListOf<UserProfileUpdatedIntegrationEvent>()
        inbox.subscribe<UserRegisteredIntegrationEvent>("test.user-registered") { registrations += it }
        inbox.subscribe<UserProfileUpdatedIntegrationEvent>("test.user-profile-updated") { updates += it }
        bus.start()

        repeat(2) { module.registerDemoUser("demo@example.com", PASSWORD, "De", "Mo", "Admin") }
        module.registerDemoUser("bad", "x", "", "", "Customer")
        assertTrue(module.adminExists())
        val external = assertNotNull(module.provisionExternalUser(identity("oidc:m", "m@example.com")))
        assertContains(external.permissions, "orders:create")
        assertNull(module.provisionExternalUser(identity("oidc:n", "m@example.com")))
        assertNull(module.permissionsOf("oidc:n"))
        profile.handle(external.userId, UpdateUserProfile.Command("New", "Name"))
        module.ensureFirstAdmin("owner@example.com", PASSWORD)

        module.outboxProcessor.processBatch()
        withTimeout(10.seconds) { while (registrations.size < 2 || updates.isEmpty()) delay(20) }
        assertEquals(setOf("demo@example.com", "m@example.com"), registrations.map { it.email }.toSet())
        assertEquals(listOf(external.userId, "New", "Name"), updates.single().let {
            listOf(it.userId, it.firstName, it.lastName)
        })
        bus.stop()
    }
}
