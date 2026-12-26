package io.modularmonolith.unit

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.OctetKeyPair
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.util.Base64URL
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import io.modularmonolith.common.OidcSettings
import io.modularmonolith.common.auth.OidcTokens
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Instant
import java.util.Date
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Verifies tokens against a local identity provider with an RSA and an Ed25519 key. */
class OidcTokensTests {
    private val rsa = RSAKeyGenerator(2048).keyID("rsa").generate()
    private val ed25519 = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val issuer = "http://127.0.0.1:${server.address.port}"
    private val tokens = OidcTokens(OidcSettings(issuer, "api", "", autoProvisionUsers = true, requireHttpsMetadata = false))

    init {
        val x = Base64URL.encode(ed25519.public.encoded.takeLast(32).toByteArray())
        val keys = JWKSet(listOf(rsa.toPublicJWK(), OctetKeyPair.Builder(Curve.Ed25519, x).keyID("ed").build()))
        answer("/.well-known/openid-configuration", """{"issuer":"$issuer","jwks_uri":"$issuer/keys"}""")
        answer("/keys", keys.toString())
        server.start()
    }

    private fun answer(path: String, json: String) {
        server.createContext(path) { exchange ->
            val body = json.toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
    }

    @AfterTest
    fun close() = server.stop(0)

    private fun claims(change: JWTClaimsSet.Builder.() -> Unit = {}): JWTClaimsSet = JWTClaimsSet.Builder()
        .subject("user-1").issuer(issuer).audience("api").claim("email", "u@example.com")
        .expirationTime(Date.from(Instant.now().plusSeconds(60))).apply(change).build()

    private fun rsaToken(claims: JWTClaimsSet) =
        SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID("rsa").build(), claims)
            .apply { sign(RSASSASigner(rsa)) }.serialize()

    private fun ed25519Token(claims: JWTClaimsSet): String {
        val header = JWSHeader.Builder(JWSAlgorithm.EdDSA).keyID("ed").build().toBase64URL()
        val input = "$header.${claims.toPayload().toBase64URL()}"
        val signature = Signature.getInstance("Ed25519").run {
            initSign(ed25519.private)
            update(input.toByteArray())
            sign()
        }
        return "$input.${Base64URL.encode(signature)}"
    }

    @Test
    fun `accepts RSA and Ed25519 signatures`() = runBlocking {
        for (token in listOf(rsaToken(claims()), ed25519Token(claims()))) {
            val verified = assertNotNull(tokens.verify(token))
            assertEquals("user-1", verified.subject)
            assertEquals("u@example.com", verified.email)
            assertEquals("oidc:".length + 64, verified.identityId.length)
        }
    }

    @Test
    fun `refuses tokens that are forged, expired or meant for someone else`() = runBlocking {
        val symmetric = SignedJWT(JWSHeader(JWSAlgorithm.HS512), claims()).apply { sign(MACSigner(ByteArray(64) { 1 })) }
        val valid = ed25519Token(claims())
        val refused = mapOf(
            "HS512" to symmetric.serialize(),
            "changed signature" to valid.dropLast(8) + "AAAAAAAA",
            "not a token" to "a.b.c",
            "audience" to rsaToken(claims { audience("other") }),
            "issuer" to rsaToken(claims { issuer("https://other") }),
            "expired" to rsaToken(claims { expirationTime(Date.from(Instant.now().minusSeconds(60))) }),
            "no expiry" to rsaToken(claims { expirationTime(null) }),
            "not yet valid" to rsaToken(claims { notBeforeTime(Date.from(Instant.now().plusSeconds(120))) }),
            "no subject" to rsaToken(claims { subject(null) }),
        )
        for ((reason, token) in refused) assertNull(tokens.verify(token), reason)
    }
}
