package io.modularmonolith.integration

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import io.modularmonolith.api.ApiHost
import io.modularmonolith.common.AppConfig
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.Date
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

private class Answer(val status: Int, val body: String) {
    val json: JsonElement get() = Json.parseToJsonElement(body)

    fun text(name: String) = json.jsonObject.getValue(name).jsonPrimitive.content
}

/** The seven Users endpoints over HTTP, with local accounts and with an external identity provider. */
@NeedsPostgres
class UsersApiTests {
    private val test = TestDatabase()
    private val http = HttpClient.newHttpClient()
    private val closers = mutableListOf<suspend () -> Unit>()
    private var base = ""

    @AfterTest
    fun close() {
        runBlocking { closers.reversed().forEach { it() } }
        http.close()
        test.close()
    }

    private suspend fun start(vararg settings: Pair<String, String>) {
        val host = ApiHost(
            AppConfig(
                mapOf(
                    "DATABASE_URL" to test.url, "PORT" to "0", "ASPNETCORE_ENVIRONMENT" to "Development",
                    "RateLimiting__AuthPermitLimit" to "1000",
                ) + settings,
            ),
        )
        closers += { host.stop() }
        host.start()
        base = "http://127.0.0.1:${host.port()}"
    }

    private fun send(method: String, path: String, token: String? = null, body: String? = null): Answer {
        val request = HttpRequest.newBuilder(URI(base + path))
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
        if (body != null) request.header("Content-Type", "application/json")
        if (token != null) request.header("Authorization", "Bearer $token")
        val response = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        return Answer(response.statusCode(), response.body())
    }

    private fun login(email: String, password: String) =
        send("POST", "/api/users/login", body = """{"email":"$email","password":"$password"}""")

    private fun token(email: String, password: String) = login(email, password).text("accessToken")

    private fun register(email: String) = send(
        "POST", "/api/users/register",
        body = """{"email":"$email","password":"Passw0rd!x","firstName":"Ada","lastName":"Lovelace"}""",
    )

    @Test
    fun `local accounts register, sign in, change their profile and are administered`() = runBlocking {
        start("Database__SeedDemoData" to "true")
        val admin = token("admin@example.com", "Demo!Admin123")

        val created = register("Api@Example.com")
        assertEquals(201, created.status)
        val id = created.text("userId")
        assertEquals("Users.EmailAlreadyInUse", register("api@example.com").text("title"))
        assertEquals(400, send("POST", "/api/users/register", body = "{}").status)
        assertEquals("Users.InvalidCredentials", login("api@example.com", "Wrong!Pass123").text("title"))
        val buyer = token("api@example.com", "Passw0rd!x")

        assertEquals(401, send("GET", "/api/users/me").status)
        val me = send("GET", "/api/users/me", buyer)
        assertEquals("api@example.com", me.text("email"))
        assertEquals("""["Customer"]""", me.json.jsonObject.getValue("roles").toString())
        assertEquals(403, send("GET", "/api/users", buyer).status)
        val page = send("GET", "/api/users?page=1&pageSize=2", admin)
        assertEquals("5", page.text("totalCount"))
        assertEquals(id, page.json.jsonObject.getValue("items").jsonArray[0].jsonObject.getValue("id").jsonPrimitive.content)

        val profile = """{"firstName":"Augusta","lastName":"King"}"""
        assertEquals(204, send("PUT", "/api/users/me/profile", buyer, profile).status)
        assertEquals("Augusta", send("GET", "/api/users/me", buyer).text("firstName"))

        assertEquals(403, send("PUT", "/api/users/$id/role", buyer, """{"roleName":"Admin"}""").status)
        assertEquals("Users.InvalidRole", send("PUT", "/api/users/$id/role", admin, """{"roleName":"X"}""").text("title"))
        assertEquals(404, send("PUT", "/api/users/nope/role", admin, """{"roleName":"Admin"}""").status)
        assertEquals(404, send("PUT", "/api/users/${Uuid.random()}/status", admin, """{"isActive":true}""").status)
        assertContains(send("PUT", "/api/users/$id/status", admin, "{}").body, "IsActive.NotEmpty")
        assertEquals(204, send("PUT", "/api/users/$id/role", admin, """{"roleName":"Admin"}""").status)
        assertEquals(200, send("GET", "/api/users", buyer).status, "the role change applies to the old token at once")

        val status = "/api/users/$id/status"
        assertEquals(204, send("PUT", status, admin, """{"isActive":false}""").status)
        assertEquals(401, send("GET", "/api/users/me", buyer).status)
        assertEquals("Users.Deactivated", login("api@example.com", "Passw0rd!x").text("title"))
        assertEquals(204, send("PUT", status, admin, """{"isActive":true}""").status)
        assertEquals(200, send("GET", "/api/users/me", buyer).status)

        val deleted = token("buyer@example.com", "Demo!Buyer123")
        assertEquals(200, send("GET", "/api/users/me", deleted).status)
        test.database.execute("DELETE FROM users.users WHERE email = 'buyer@example.com'")
        assertEquals("Users.NotFound", send("GET", "/api/users/me", deleted).text("title"))
    }

    @Test
    fun `the configured first administrator can sign in after startup`() = runBlocking {
        start("FirstAdmin__Email" to "owner@example.com", "FirstAdmin__Password" to "Owner!Passw0rd")
        val owner = token("owner@example.com", "Owner!Passw0rd")
        assertEquals("1", send("GET", "/api/users", owner).text("totalCount"))
    }

    @Test
    fun `an external identity provider signs users in and local passwords are off`() = runBlocking {
        val key = RSAKeyGenerator(2048).keyID("k").generate()
        val provider = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val issuer = "http://127.0.0.1:${provider.address.port}"
        fun answer(path: String, json: String) {
            provider.createContext(path) { exchange ->
                val body = json.toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }
        answer("/.well-known/openid-configuration", """{"issuer":"$issuer","jwks_uri":"$issuer/keys"}""")
        answer("/keys", JWKSet(key.toPublicJWK()).toString())
        provider.start()
        closers += { provider.stop(0) }

        fun signed(subject: String, email: String): String {
            val claims = JWTClaimsSet.Builder().subject(subject).issuer(issuer).audience("api").claim("email", email)
                .claim("name", "Grace Hopper").expirationTime(Date.from(Instant.now().plusSeconds(600))).build()
            return SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k").build(), claims)
                .apply { sign(RSASSASigner(key)) }.serialize()
        }

        start(
            "Authentication__Mode" to "Oidc",
            "Authentication__Oidc__Authority" to issuer,
            "Authentication__Oidc__Audience" to "api",
            "Authentication__Oidc__RequireHttpsMetadata" to "false",
            "FirstAdmin__OidcSubject" to "the-owner",
        )
        for (answer in listOf(register("a@example.com"), login("a@example.com", "Passw0rd!x"))) {
            assertEquals("Users.LocalAuthDisabled", answer.text("title"))
        }

        val owner = signed("the-owner", "Owner@Example.com")
        assertEquals(200, send("GET", "/api/users", owner).status)
        val user = signed("someone", "someone@example.com")
        val me = send("GET", "/api/users/me", user)
        assertEquals(listOf("Grace", "Hopper"), listOf(me.text("firstName"), me.text("lastName")))
        assertEquals(403, send("GET", "/api/users", user).status)
        // Another subject with a registered email gets no account and, above all, not this one.
        assertEquals(401, send("GET", "/api/users/me", signed("impostor", "someone@example.com")).status)

        val status = "/api/users/${me.text("id")}/status"
        assertEquals(204, send("PUT", status, owner, """{"isActive":false}""").status)
        assertEquals(401, send("GET", "/api/users/me", user).status, "signing in again must not activate the account")
    }
}
