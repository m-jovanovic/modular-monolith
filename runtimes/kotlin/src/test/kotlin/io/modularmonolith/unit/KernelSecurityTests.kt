package io.modularmonolith.unit

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.PlainJWT
import com.nimbusds.jwt.SignedJWT
import io.modularmonolith.common.JwtSettings
import io.modularmonolith.common.RateLimitSettings
import io.modularmonolith.common.auth.ExternalIdentity
import io.modularmonolith.common.auth.LocalTokens
import io.modularmonolith.common.auth.NativeArgon2id
import io.modularmonolith.common.auth.PasswordHasher
import io.modularmonolith.common.auth.PermissionCache
import io.modularmonolith.common.auth.PermissionService
import io.modularmonolith.common.auth.RequestAuthenticator
import io.modularmonolith.common.auth.TokenClaims
import io.modularmonolith.common.auth.UserPermissions
import io.modularmonolith.common.web.RateLimiter
import io.modularmonolith.common.web.TrustedProxies
import kotlinx.coroutines.runBlocking
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.util.Base64
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource
import kotlin.time.toJavaInstant
import kotlin.uuid.Uuid

class KernelSecurityTests {
    private val secret = "k".repeat(64)
    private val settings = JwtSettings("issuer", "audience", secret, 10)

    private class FixedClock(var instant: Instant) : Clock {
        override fun now() = instant
    }

    private val clock = FixedClock(Instant.parse("2026-01-01T00:00:00Z"))
    private val tokens = LocalTokens(settings, clock)

    @Test
    fun `a local token identifies its user until it expires`() = runBlocking {
        val id = Uuid.generateV7()
        val token = tokens.create(id, "local|1", "a@b.co", listOf("Admin"))
        val claims = assertNotNull(tokens.verify(token))
        assertEquals(id.toString(), claims.subject)
        assertEquals("local|1", claims.identityId)
        assertEquals("a@b.co", claims.email)

        clock.instant += 10.minutes + 30.seconds
        assertNotNull(tokens.verify(token), "within the clock skew")
        clock.instant += 1.seconds
        assertNull(tokens.verify(token), "expired")
        clock.instant -= 11.minutes + 2.seconds
        assertNull(tokens.verify(token), "not yet valid")
    }

    private fun signed(
        algorithm: JWSAlgorithm = JWSAlgorithm.HS512,
        change: JWTClaimsSet.Builder.() -> Unit = {},
    ): String {
        val claims = JWTClaimsSet.Builder().subject("s").issuer("issuer").audience("audience")
            .expirationTime(Date.from((clock.instant + 1.minutes).toJavaInstant())).apply(change).build()
        return SignedJWT(JWSHeader(algorithm), claims).apply { sign(MACSigner(secret.toByteArray())) }.serialize()
    }

    @Test
    fun `tampered and foreign tokens are refused`() = runBlocking {
        val minimal = assertNotNull(tokens.verify(signed()))
        assertEquals("s", minimal.identityId, "without nameid the subject identifies the user")
        assertEquals("", minimal.email)

        val (header, payload, signature) = signed().split('.')
        val other = signed { subject("admin") }.split('.')
        val refused = mapOf(
            "changed payload" to "$header.${other[1]}.$signature",
            "changed signature" to "$header.$payload.${other[2]}",
            "no signature" to "$header.$payload.",
            "unsigned" to PlainJWT(JWTClaimsSet.Builder().subject("s").build()).serialize(),
            "another algorithm" to signed(JWSAlgorithm.HS256),
            "issuer" to signed { issuer("other") },
            "audience" to signed { audience("other") },
            "no expiry" to signed { expirationTime(null) },
            "no subject" to signed { subject(null) },
            "garbage" to "not-a-token",
        )
        for ((reason, token) in refused) assertNull(tokens.verify(token), reason)
    }

    @Test
    fun `argon2id hashes that libsodium cannot compute use the JVM implementation`() = runBlocking {
        assertFalse(NativeArgon2id.supports(parallelism = 2, saltLength = 16))
        assertFalse(NativeArgon2id.supports(parallelism = 1, saltLength = 8))
        val salt = ByteArray(8) { it.toByte() }
        val hash = ByteArray(32)
        Argon2BytesGenerator().apply {
            init(
                Argon2Parameters.Builder(Argon2Parameters.ARGON2_id).withVersion(Argon2Parameters.ARGON2_VERSION_13)
                    .withMemoryAsKB(64).withIterations(1).withParallelism(2).withSalt(salt).build(),
            )
        }.generateBytes("password".toByteArray(), hash)
        val base64 = Base64.getEncoder().withoutPadding()
        val encoded = "\$argon2id\$v=19\$m=64,t=1,p=2\$${base64.encodeToString(salt)}\$${base64.encodeToString(hash)}"
        PasswordHasher().use {
            assertTrue(it.verify("password", encoded))
            assertFalse(it.verify("Password", encoded))
            it.verifyNothing("anything")
        }
    }

    @Test
    fun `libsodium and the JVM agree where the library is installed`() {
        val salt = ByteArray(16) { 7 }
        if (NativeArgon2id.supports(1, salt.size)) {
            val native = NativeArgon2id.derive("pw".toByteArray(), salt, 64, 1, 32)
            val jvm = ByteArray(32)
            Argon2BytesGenerator().apply {
                init(
                    Argon2Parameters.Builder(Argon2Parameters.ARGON2_id).withVersion(Argon2Parameters.ARGON2_VERSION_13)
                        .withMemoryAsKB(64).withIterations(1).withParallelism(1).withSalt(salt).build(),
                )
            }.generateBytes("pw".toByteArray(), jvm)
            assertContentEquals(jvm, native)
        } else {
            assertFailsWith<IllegalStateException> { NativeArgon2id.derive(ByteArray(0), salt, 64, 1, 32) }
        }
    }

    @Test
    fun `permissions are cached for their lifetime and dropped on invalidation`() = runBlocking {
        val time = TestTimeSource()
        val cache = PermissionCache(1.minutes, time)
        var loads = 0
        val load = suspend { UserPermissions(Uuid.NIL, setOf("${++loads}")) }
        assertEquals(setOf("1"), cache.getOrLoad("a", load)?.permissions)
        assertEquals(setOf("1"), cache.getOrLoad("a", load)?.permissions)
        time += 1.minutes
        assertEquals(setOf("2"), cache.getOrLoad("a", load)?.permissions)
        cache.invalidate("a")
        assertEquals(setOf("3"), cache.getOrLoad("a", load)?.permissions)
        assertNull(cache.getOrLoad("unknown") { null })
        assertNotNull(cache.getOrLoad("unknown", load), "a missing user is not cached")
    }

    @Test
    fun `permissions loaded while a role changes are not cached`() = runBlocking {
        val cache = PermissionCache()
        var loads = 0
        repeat(2) {
            cache.getOrLoad("a") {
                if (loads++ == 0) cache.invalidate("a")
                UserPermissions(Uuid.NIL, emptySet())
            }
        }
        assertEquals(2, loads)
    }

    @Test
    fun `a full cache drops expired entries`() = runBlocking {
        val time = TestTimeSource()
        val cache = PermissionCache(1.minutes, time)
        repeat(10_000) { cache.getOrLoad("user-$it") { UserPermissions(Uuid.NIL, emptySet()) } }
        time += 2.minutes
        cache.getOrLoad("one-more") { UserPermissions(Uuid.NIL, emptySet()) }
        var reloaded = false
        cache.getOrLoad("user-0") { UserPermissions(Uuid.NIL, emptySet()).also { reloaded = true } }
        assertTrue(reloaded)
    }

    @Test
    fun `the rate limit is a fixed window per client`() {
        val time = TestTimeSource()
        val limiter = RateLimiter(RateLimitSettings(2, 60.seconds), time)
        assertNull(limiter.secondsUntilAllowed("a"))
        assertNull(limiter.secondsUntilAllowed("a"))
        assertEquals(60, limiter.secondsUntilAllowed("a"))
        assertNull(limiter.secondsUntilAllowed("b"))
        time += 59.seconds + kotlin.time.Duration.parse("500ms")
        assertEquals(1, limiter.secondsUntilAllowed("a"))
        time += 1.seconds
        assertNull(limiter.secondsUntilAllowed("a"))
        repeat(10_001) { limiter.secondsUntilAllowed("client-$it") }
        time += 61.seconds
        assertNull(limiter.secondsUntilAllowed("a"))
    }

    @Test
    fun `only the last untrusted hop of a forwarded chain is the client`() {
        val proxies = TrustedProxies.parse(" 10.0.0.0/8 , 192.168.1.5, ")
        assertEquals("203.0.113.9", proxies.clientIp("203.0.113.9", "1.2.3.4"), "an untrusted peer is the client")
        assertEquals("1.2.3.4", proxies.clientIp("127.0.0.1", "9.9.9.9, 1.2.3.4, 10.1.1.1, 192.168.1.5"))
        assertEquals("192.168.1.6", proxies.clientIp("10.0.0.1", "1.2.3.4, 192.168.1.6"))
        assertEquals("10.2.2.2", proxies.clientIp("10.0.0.1", "junk, 10.2.2.2"), "an unreadable hop ends the chain")
        assertEquals("10.0.0.1", proxies.clientIp("::ffff:10.0.0.1", null))
        assertEquals("not-an-address", proxies.clientIp("not-an-address", "1.2.3.4"))
        for (bad in listOf("host.example", "10.0.0.0/33", "10.0.0.0/x", "::1/129")) {
            assertFailsWith<IllegalStateException>(bad) { TrustedProxies.parse(bad) }
        }
    }

    private class FakeUsers(var known: UserPermissions?, var hasAdmin: Boolean = false) : PermissionService {
        val provisioned = mutableListOf<ExternalIdentity>()
        override suspend fun permissionsOf(identityId: String) = known
        override suspend fun adminExists() = hasAdmin
        override suspend fun provisionExternalUser(identity: ExternalIdentity): UserPermissions {
            provisioned += identity
            return UserPermissions(Uuid.NIL, setOf("new"))
        }
    }

    private suspend fun authenticate(
        users: FakeUsers,
        claims: TokenClaims,
        external: RequestAuthenticator.ExternalUsers?,
    ) = RequestAuthenticator({ claims }, users, PermissionCache(), external).authenticate("bearer x")

    @Test
    fun `an unknown user or a missing token is not authenticated`() = runBlocking {
        val users = FakeUsers(null)
        val claims = TokenClaims("s", "id", "a@b.co")
        assertNull(authenticate(users, claims, null))
        val authenticator = RequestAuthenticator({ null }, users, PermissionCache())
        for (header in listOf(null, "Basic x", "Bearer x")) assertNull(authenticator.authenticate(header))
        users.known = UserPermissions(Uuid.NIL, setOf("p"))
        val user = assertNotNull(authenticate(users, claims, null))
        assertEquals("id", user.identityId)
        assertEquals("a@b.co", user.email)
        assertEquals(setOf("p"), user.permissions)
    }

    @Test
    fun `an external user is provisioned with the names the provider sent`() = runBlocking {
        val external = RequestAuthenticator.ExternalUsers(autoProvision = true, firstAdminSubject = "")
        val expected = listOf(
            TokenClaims("s", "i", "A@B.co", "Ada", "Lovelace") to ("Ada" to "Lovelace"),
            TokenClaims("s", "i", "A@B.co", fullName = "Grace Brewster Hopper") to ("Grace" to "Brewster Hopper"),
            TokenClaims("s", "i", "A@B.co", givenName = "Ada", fullName = "Ada King") to ("Ada" to "User"),
            TokenClaims("s", "i", "A@B.co") to ("A" to "User"),
            TokenClaims("s", "i", "@b.co") to ("i" to "User"),
        )
        for ((claims, names) in expected) {
            val users = FakeUsers(null)
            assertNotNull(authenticate(users, claims, external))
            val identity = users.provisioned.single()
            assertEquals(names, identity.firstName to identity.lastName)
            assertEquals(claims.email.lowercase(), identity.email)
            assertFalse(identity.isFirstAdmin)
        }
    }

    @Test
    fun `provisioning can be off, except for the first administrator`() = runBlocking {
        val external = RequestAuthenticator.ExternalUsers(autoProvision = false, firstAdminSubject = "root")
        val stranger = FakeUsers(null)
        assertNull(authenticate(stranger, TokenClaims("s", "i", "a@b.co"), external))
        assertTrue(stranger.provisioned.isEmpty())

        val root = FakeUsers(UserPermissions(Uuid.NIL, emptySet()))
        assertNotNull(authenticate(root, TokenClaims("root", "i", "a@b.co"), external))
        assertTrue(root.provisioned.single().isFirstAdmin)

        val later = FakeUsers(UserPermissions(Uuid.NIL, emptySet()), hasAdmin = true)
        assertNotNull(authenticate(later, TokenClaims("root", "i", "a@b.co"), external))
        assertTrue(later.provisioned.isEmpty())
    }
}
