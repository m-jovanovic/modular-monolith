package io.modularmonolith.modules.users

import io.modularmonolith.common.auth.ExternalIdentity
import io.modularmonolith.common.auth.LocalTokens
import io.modularmonolith.common.auth.PasswordHasher
import io.modularmonolith.common.auth.PermissionCache
import io.modularmonolith.common.auth.PermissionService
import io.modularmonolith.common.auth.UserPermissions
import io.modularmonolith.common.domain.DomainError
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.modules.AppModule
import io.modularmonolith.common.modules.ModuleServices
import io.modularmonolith.common.web.ApiRoutes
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
import io.modularmonolith.modules.users.features.UserProfileUpdatedHandler
import io.modularmonolith.modules.users.features.UserRegisteredHandler
import io.modularmonolith.modules.users.features.changeUserRole
import io.modularmonolith.modules.users.features.changeUserStatus
import io.modularmonolith.modules.users.features.getCurrentUser
import io.modularmonolith.modules.users.features.getUsers
import io.modularmonolith.modules.users.features.loginUser
import io.modularmonolith.modules.users.features.registerUser
import io.modularmonolith.modules.users.features.updateUserProfile
import org.slf4j.LoggerFactory

/** What only this module needs from the host. [tokens] signs the tokens of LocalJwt mode. */
class UsersSecurity(val tokens: LocalTokens, val passwords: PasswordHasher, val permissionCache: PermissionCache)

/** Accounts, roles and permissions. It answers the permission checks of every endpoint. */
class UsersModule(services: ModuleServices, private val security: UsersSecurity) :
    AppModule("Users", "users", services), PermissionService {
    private val clock = services.clock
    private val isOidc = services.config.isOidc
    private val db = UsersDb(services.database, outbox)
    private val queries = UserQueries(services.database)
    private val permissions = PermissionQueries(services.database)
    private val registerUser = RegisterUser(db, security.passwords, clock)
    private val createFirstAdmin = CreateFirstAdmin(db, permissions, registerUser, security.passwords)
    private val provisionExternalUser = ProvisionExternalUser(db, permissions, clock)

    init {
        domainEvents.on(UserRegisteredHandler(queries, services.eventBus))
        domainEvents.on(UserProfileUpdatedHandler(services.eventBus))
    }

    override fun mapEndpoints(routes: ApiRoutes) = with(routes) {
        registerUser(registerUser, isOidc)
        loginUser(LoginUser(queries, security.tokens, security.passwords::verifyForLogin), isOidc)
        getCurrentUser(queries)
        getUsers(queries)
        updateUserProfile(UpdateUserProfile(db, clock))
        changeUserRole(ChangeUserRole(db, security.permissionCache))
        changeUserStatus(ChangeUserStatus(db, security.permissionCache))
    }

    override suspend fun permissionsOf(identityId: String): UserPermissions? = permissions.permissionsOf(identityId)

    override suspend fun adminExists(): Boolean = permissions.adminExists()

    /** Null when the account cannot be created, for example because another one has the email. */
    override suspend fun provisionExternalUser(identity: ExternalIdentity): UserPermissions? =
        when (provisionExternalUser.handle(identity)) {
            is Ok -> permissions.permissionsOf(identity.identityId)
            is DomainError -> null
        }

    /** Registers a demo account with [role], unless the email is taken. */
    suspend fun registerDemoUser(email: String, password: String, firstName: String, lastName: String, role: String) {
        val command = RegisterUser.Command(email, password, firstName, lastName)
        val result = registerUser.handle(command, checkNotNull(Role.fromName(role)) { "Unknown demo role '$role'." })
        if (result is DomainError && result != UserErrors.emailAlreadyInUse) {
            log.warn("A demo account was not created: {}", result.code)
        }
    }

    /**
     * Makes the configured account the administrator while there is none (conformance spec 4.4). A refusal is logged
     * and does not stop the host, which would otherwise be unreachable over one setting.
     */
    suspend fun ensureFirstAdmin(email: String, password: String) = createFirstAdmin.ensure(email, password)

    private companion object {
        val log = LoggerFactory.getLogger(UsersModule::class.java)
    }
}
