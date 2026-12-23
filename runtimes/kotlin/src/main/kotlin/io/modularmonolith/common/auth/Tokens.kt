package io.modularmonolith.common.auth

import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jose.crypto.MACVerifier
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.modularmonolith.common.JwtSettings
import java.text.ParseException
import java.time.Instant
import java.util.Date
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaInstant
import kotlin.uuid.Uuid

/** What a verified token says about its user. */
class TokenClaims(
    val subject: String,
    val identityId: String,
    val email: String,
    val givenName: String? = null,
    val familyName: String? = null,
    val fullName: String? = null,
)

/** Verifies the bearer tokens of the configured `Authentication__Mode`. */
fun interface TokenVerifier {
    /** Null when the token is not valid. */
    suspend fun verify(token: String): TokenClaims?
}

internal val CLOCK_SKEW: Duration = 30.seconds

/** Creates and verifies the HS512 tokens of LocalJwt mode. */
class LocalTokens(private val settings: JwtSettings, private val clock: Clock = Clock.System) : TokenVerifier {
    private val secret = settings.secretKey.toByteArray()

    fun create(userId: Uuid, identityId: String, email: String, roles: Collection<String>): String {
        val now = clock.now()
        val issuedAt = Date.from(now.toJavaInstant())
        val claims = JWTClaimsSet.Builder()
            .subject(userId.toString())
            .claim("nameid", identityId)
            .claim("email", email)
            .claim("roles", roles.toList())
            .jwtID(Uuid.random().toString())
            .issuer(settings.issuer)
            .audience(settings.audience)
            .issueTime(issuedAt)
            .notBeforeTime(issuedAt)
            .expirationTime(Date.from((now + settings.expirationMinutes.minutes).toJavaInstant()))
            .build()
        return SignedJWT(JWSHeader(JWSAlgorithm.HS512), claims).apply { sign(MACSigner(secret)) }.serialize()
    }

    override suspend fun verify(token: String): TokenClaims? = try {
        val jwt = SignedJWT.parse(token)
        val claims = jwt.jwtClaimsSet
        // Only HS512: the token must not choose another algorithm for this key.
        if (jwt.header.algorithm == JWSAlgorithm.HS512 && jwt.verify(MACVerifier(secret)) && isCurrent(claims)) {
            read(claims)
        } else {
            null
        }
    } catch (_: ParseException) {
        null
    } catch (_: JOSEException) {
        null
    }

    private fun isCurrent(claims: JWTClaimsSet): Boolean {
        val now = clock.now()
        val earliest: Instant = (now - CLOCK_SKEW).toJavaInstant()
        val latest: Instant = (now + CLOCK_SKEW).toJavaInstant()
        val expires: Date? = claims.expirationTime
        val notBefore: Date? = claims.notBeforeTime
        return expires != null && !expires.toInstant().isBefore(earliest) &&
            (notBefore == null || !notBefore.toInstant().isAfter(latest)) &&
            claims.issuer == settings.issuer && settings.audience in claims.audience
    }

    private fun read(claims: JWTClaimsSet): TokenClaims? {
        val subject = claims.subject ?: return null
        return TokenClaims(
            subject = subject,
            identityId = claims.text("nameid") ?: subject,
            email = claims.text("email").orEmpty(),
        )
    }
}

/** The claim as trimmed text, or null when it is missing or blank. */
internal fun JWTClaimsSet.text(name: String): String? = getClaim(name)?.toString()?.trim()?.ifEmpty { null }
