package io.modularmonolith.common.auth

import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSVerifier
import com.nimbusds.jose.crypto.factories.DefaultJWSVerifierFactory
import com.nimbusds.jose.crypto.impl.BaseJWSProvider
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKMatcher
import com.nimbusds.jose.jwk.JWKSelector
import com.nimbusds.jose.jwk.OctetKeyPair
import com.nimbusds.jose.jwk.source.JWKSource
import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.proc.BadJOSEException
import com.nimbusds.jose.proc.JWSKeySelector
import com.nimbusds.jose.proc.JWSVerificationKeySelector
import com.nimbusds.jose.proc.JWSVerifierFactory
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jose.util.Base64URL
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier
import com.nimbusds.jwt.proc.DefaultJWTProcessor
import io.modularmonolith.common.OidcSettings
import io.modularmonolith.common.rethrowIfCancelled
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.GeneralSecurityException
import java.security.Key
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.text.ParseException
import java.time.Duration

/**
 * Verifies the tokens of an external identity provider in Oidc mode: only asymmetric signatures, with keys from the
 * provider's discovery document, and the configured issuer and audience.
 */
class OidcTokens(private val settings: OidcSettings) : TokenVerifier {
    private val discovery = Mutex()

    @Volatile
    private var processor: DefaultJWTProcessor<SecurityContext>? = null

    // The provider's keys are fetched with blocking calls, also later when a token names a key that is not cached.
    override suspend fun verify(token: String): TokenClaims? = withContext(Dispatchers.IO) {
        try {
            val jwt = SignedJWT.parse(token)
            if (jwt.header.algorithm in ALGORITHMS) read(processor().process(jwt, null)) else null
        } catch (_: ParseException) {
            null
        } catch (_: BadJOSEException) {
            null
        } catch (e: Exception) {
            e.rethrowIfCancelled()
            log.warn("A token could not be verified with the identity provider: {}", e.message)
            null
        }
    }

    private suspend fun processor(): DefaultJWTProcessor<SecurityContext> =
        processor ?: discovery.withLock { processor ?: discover().also { processor = it } }

    private fun discover(): DefaultJWTProcessor<SecurityContext> {
        val metadataUrl = settings.metadataAddress
            .ifEmpty { settings.authority.trimEnd('/') + "/.well-known/openid-configuration" }
        requireSecure(metadataUrl)
        val request = HttpRequest.newBuilder(URI(metadataUrl)).timeout(TIMEOUT).build()
        val document = HttpClient.newBuilder().connectTimeout(TIMEOUT).build().use { http ->
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            check(response.statusCode() in 200..299) { "OIDC discovery answered ${response.statusCode()}." }
            Json.parseToJsonElement(response.body()).jsonObject
        }
        check(document["issuer"]?.jsonPrimitive?.content == settings.authority) {
            "The issuer of the OIDC discovery document is not the configured authority."
        }
        val jwksUrl = checkNotNull(document["jwks_uri"]?.jsonPrimitive?.content) {
            "The OIDC discovery document has no jwks_uri."
        }
        requireSecure(jwksUrl)
        val keys = JWKSourceBuilder.create<SecurityContext>(URI(jwksUrl).toURL()).build()
        return DefaultJWTProcessor<SecurityContext>().apply {
            jwsKeySelector = KeySelector(keys)
            jwsVerifierFactory = VerifierFactory()
            jwtClaimsSetVerifier = DefaultJWTClaimsVerifier<SecurityContext>(
                setOf(settings.audience),
                JWTClaimsSet.Builder().issuer(settings.authority).build(),
                setOf("exp"),
                null,
            ).apply { maxClockSkew = CLOCK_SKEW.inWholeSeconds.toInt() }
        }
    }

    private fun requireSecure(url: String) = check(
        !settings.requireHttpsMetadata || url.startsWith("https://", ignoreCase = true),
    ) { "OIDC metadata URLs must use https://." }

    private fun read(claims: JWTClaimsSet): TokenClaims? {
        val subject = claims.subject?.ifBlank { null } ?: return null
        val identityId = identityOf(claims.issuer, subject)
        return TokenClaims(
            subject = subject,
            identityId = identityId,
            email = claims.text("email") ?: claims.text("preferred_username") ?: claims.text("upn")
                ?: "${identityId.removePrefix(IDENTITY_PREFIX)}@external.idp.local",
            givenName = claims.text("given_name"),
            familyName = claims.text("family_name"),
            fullName = claims.text("name"),
        )
    }

    /** The JOSE library verifies EdDSA only with another library, but the JDK supports it. */
    private class KeySelector(private val keys: JWKSource<SecurityContext>) : JWSKeySelector<SecurityContext> {
        private val others = JWSVerificationKeySelector(ALGORITHMS - JWSAlgorithm.EdDSA, keys)

        override fun selectJWSKeys(header: JWSHeader, context: SecurityContext?): List<Key> {
            if (header.algorithm != JWSAlgorithm.EdDSA) return others.selectJWSKeys(header, context)
            return keys.get(JWKSelector(JWKMatcher.forJWSHeader(header)), context)
                .filterIsInstance<OctetKeyPair>()
                .filter { it.curve == Curve.Ed25519 }
                .map { publicKey(it) }
        }

        private fun publicKey(key: OctetKeyPair): PublicKey = KeyFactory.getInstance("Ed25519")
            .generatePublic(X509EncodedKeySpec(ED25519_KEY_INFO.hexToByteArray() + key.decodedX))
    }

    private class VerifierFactory : JWSVerifierFactory by OTHERS {
        override fun createJWSVerifier(header: JWSHeader, key: Key): JWSVerifier =
            if (header.algorithm == JWSAlgorithm.EdDSA && key is PublicKey) {
                Ed25519Verifier(key)
            } else {
                OTHERS.createJWSVerifier(header, key)
            }
    }

    private class Ed25519Verifier(private val key: PublicKey) :
        BaseJWSProvider(setOf(JWSAlgorithm.EdDSA)), JWSVerifier {
        override fun verify(header: JWSHeader, signingInput: ByteArray, signature: Base64URL): Boolean = try {
            // A critical header parameter that is not understood makes the token invalid (RFC 7515, 4.1.11).
            header.criticalParams.isNullOrEmpty() && Signature.getInstance("Ed25519").run {
                initVerify(key)
                update(signingInput)
                verify(signature.decode())
            }
        } catch (e: GeneralSecurityException) {
            throw JOSEException(e.message, e)
        }
    }

    companion object {
        private const val IDENTITY_PREFIX = "oidc:"

        /** The start of an X.509 public key that holds a raw Ed25519 key (RFC 8410). */
        private const val ED25519_KEY_INFO = "302a300506032b6570032100"
        private val TIMEOUT = Duration.ofSeconds(5)
        private val ALGORITHMS = setOf(
            JWSAlgorithm.RS256, JWSAlgorithm.RS384, JWSAlgorithm.RS512,
            JWSAlgorithm.PS256, JWSAlgorithm.PS384, JWSAlgorithm.PS512,
            JWSAlgorithm.ES256, JWSAlgorithm.ES384, JWSAlgorithm.ES512,
            JWSAlgorithm.EdDSA,
        )
        private val OTHERS = DefaultJWSVerifierFactory()
        private val log = LoggerFactory.getLogger(OidcTokens::class.java)

        /** The identity stored for an external user. It includes the issuer, because a subject is unique only there. */
        internal fun identityOf(issuer: String, subject: String): String = IDENTITY_PREFIX +
            MessageDigest.getInstance("SHA-256").digest("$issuer\u0000$subject".toByteArray()).toHexString()
    }
}
