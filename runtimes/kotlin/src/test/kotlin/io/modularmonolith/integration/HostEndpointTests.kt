package io.modularmonolith.integration

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** The HTTP pipeline and the system endpoints of a running application. */
@NeedsPostgres
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HostEndpointTests {
    private lateinit var app: HostFixture

    @BeforeAll
    fun start(): Unit = runBlocking {
        app = HostFixture(
            "OTEL_EXPORTER_OTLP_ENDPOINT" to "http://collector:4317",
            "OTEL_EXPORTER_OTLP_PROTOCOL" to "grpc",
        ).start()
    }

    @AfterAll
    fun stop() = app.close()

    private val categories = "/api/catalog/categories"

    @Test
    fun `reports health, readiness, architecture and the demo personas`() {
        assertEquals("Healthy", app.call("GET", "/health").expect(200).text("status"))
        val ready = app.call("GET", "/ready").expect(200)
        assertEquals(5, ready.json.jsonObject.getValue("checks").jsonArray.size)
        val architecture = app.call("GET", "/api/system/architecture").expect(200)
        assertEquals("Kotlin 2.5 (Ktor + Coroutines)", architecture.text("runtime"))
        assertEquals("in-memory", architecture.text("messagingTransport"))
        assertContains(architecture.body, "\"moduleName\":\"Catalog\",\"schemaName\":\"catalog\",\"dbContext\":\"CatalogDbContext\"")
        assertContains(architecture.body, "\"oidcAuthority\":null")
        assertEquals("false", architecture.json.jsonObject.getValue("openTelemetry").jsonObject
            .getValue("otlpExporterEnabled").jsonPrimitive.content)
        val personas = app.call("GET", "/api/system/demo-personas").expect(200).json.jsonArray
        assertEquals("Admin", personas.first().jsonObject.getValue("role").jsonPrimitive.content)
    }

    @Test
    fun `describes every endpoint and its permission in OpenAPI`() {
        val paths = app.call("GET", "/openapi/v1.json").expect(200).json.jsonObject.getValue("paths").jsonObject
        val create = paths.getValue(categories).jsonObject.getValue("post").jsonObject
        assertContains(create.getValue("description").toString(), "catalog:modify")
        assertContains(create.getValue("security").toString(), "bearer")
        val read = paths.getValue("/api/catalog/products/{id}").jsonObject.getValue("get").jsonObject
        assertNull(read["security"])
        assertContains(read.getValue("parameters").toString(), "\"name\":\"id\"")
        assertContains(paths.getValue("/health").toString(), "System")
        assertTrue("get" in paths.getValue("/api/inventory/overview").jsonObject)
    }

    @Test
    fun `user search combines role and account status before paging`() {
        val query = "/api/users?search=ADMIN%40example.com&role=Admin"
        val result = app.call("GET", "$query&status=Active&pageSize=1", token = app.admin).expect(200)
        assertEquals("1", result.text("totalCount"))
        val user = result.json.jsonObject.getValue("items").jsonArray.single().jsonObject
        assertEquals("admin@example.com", user.getValue("email").jsonPrimitive.content)
        val inactive = app.call("GET", "$query&status=Deactivated", token = app.admin).expect(200)
        assertEquals("0", inactive.text("totalCount"))
    }

    @Test
    fun `answers 401 without a valid token and 403 without the permission`() {
        val body = """{"slug":"x","name":"x"}"""
        for (token in listOf(null, "junk", app.admin.dropLast(4) + "AAAA")) {
            assertEquals("", app.call("POST", categories, body, token).expect(401).body)
        }
        assertEquals("", app.call("POST", categories, body, app.buyer).expect(403).body)
        app.call("GET", "/api/system/outbox/failed", token = app.buyer).expect(403)
        app.call("GET", "/api/system/event-bus/dead-letters").expect(401)
    }

    @Test
    fun `refuses bodies that are too large, not JSON or not declared as JSON`() {
        fun post(body: String, type: String = "application/json") =
            app.call("POST", categories, body, app.admin, mapOf("Content-Type" to type))
        assertContains(post("{").expect(400).body, "Request.InvalidJson")
        post("{}", "text/plain").expect(415)
        assertContains(post("{}", "application/problem+json").expect(400).body, "Slug.NotEmpty")
        post("x".repeat(1024 * 1024 + 1)).expect(413)
        app.call("POST", categories, token = app.admin).expect(400)
        app.call("GET", "/api/catalog/products?page=x").expect(400)
        app.call("GET", "/api/catalog/products?categoryId=x").expect(400)
        app.call("GET", "/api/catalog/products?page=&pageSize=%20").expect(200)
    }

    @Test
    fun `continues the caller's trace and starts one otherwise`() {
        val trace = "0af7651916cd43dd8448eb211c80319c"
        val echoed = app.call("GET", "/health", headers = mapOf("traceparent" to "00-$trace-b7ad6b7169203331-01"))
        assertContains(echoed.header("traceparent").orEmpty(), "00-$trace-")
        val fresh = app.call("GET", "/health", headers = mapOf("traceparent" to "junk")).header("traceparent")
        assertTrue(fresh.orEmpty().startsWith("00-") && trace !in fresh.orEmpty(), fresh)
    }

    @Test
    fun `lets only the configured origins read responses`() {
        val origin = "http://localhost:5173"
        val allowed = app.call("GET", "/health", headers = mapOf("Origin" to origin))
        assertEquals(origin, allowed.header("Access-Control-Allow-Origin"))
        assertEquals("Origin", allowed.header("Vary"))
        val other = app.call("GET", "/health", headers = mapOf("Origin" to "https://evil.example"))
        assertNull(other.header("Access-Control-Allow-Origin"))

        fun preflight(from: String) = app.call(
            "OPTIONS", categories,
            headers = mapOf("Origin" to from, "Access-Control-Request-Method" to "POST", "Access-Control-Request-Headers" to "authorization"),
        ).expect(204)
        assertEquals("authorization", preflight(origin).header("Access-Control-Allow-Headers"))
        assertContains(preflight(origin).header("Access-Control-Allow-Methods").orEmpty(), "DELETE")
        assertNull(preflight("https://evil.example").header("Access-Control-Allow-Methods"))
    }

    @Test
    fun `answers unknown routes and methods with problems`() {
        assertContains(app.call("GET", "/api/nope").expect(404).body, "General.NotFound")
        val wrong = app.call("DELETE", categories).expect(405)
        assertEquals("GET, POST", wrong.header("Allow"))
    }

    @Test
    fun `lists and retries failed outbox messages`(): Unit = runBlocking {
        val id = Uuid.generateV7()
        app.test.database.execute(
            "INSERT INTO catalog.outbox_messages (id, type, content, occurred_on_utc) VALUES (?, 'Gone.v1', '{}', now())", id,
        )
        withTimeout(10.seconds) {
            while (id.toString() !in app.call("GET", "/api/system/outbox/failed", token = app.admin).expect(200).body) {
                delay(100.milliseconds)
            }
        }
        app.call("POST", "/api/system/outbox/catalog/$id/retry", token = app.admin).expect(204)
        app.call("POST", "/api/system/outbox/nope/$id/retry", token = app.admin).expect(404)
        app.call("POST", "/api/system/outbox/catalog/${Uuid.NIL}/retry", token = app.admin).expect(404)
        app.test.database.execute("DELETE FROM catalog.outbox_messages WHERE id = ?", id)
    }

    @Test
    fun `shows dead letters and handles unknown ids and subscriptions`() {
        assertEquals("[]", app.call("GET", "/api/system/event-bus/dead-letters", token = app.admin).expect(200).body)
        app.call("POST", "/api/system/event-bus/dead-letters/${Uuid.NIL}/replay", token = app.admin).expect(404)
        app.call("POST", "/api/system/event-bus/dead-letters/x/replay", token = app.admin).expect(404)
        app.call("POST", "/api/system/event-bus/subscriptions/nope/redrive", token = app.admin).expect(404)
        val name = app.call("GET", "/api/system/architecture").json.jsonObject.getValue("eventBus").jsonObject
            .getValue("subscriptions").jsonArray.first().jsonObject.getValue("subscriptionName").jsonPrimitive.content
        val redriven = app.call("POST", "/api/system/event-bus/subscriptions/$name/redrive", token = app.admin)
        assertEquals("""{"moved":0}""", redriven.expect(200).body)
    }

    @Test
    fun `limits sign-ins by the client a trusted proxy names`(): Unit = runBlocking {
        HostFixture("RateLimiting__AuthPermitLimit" to "2", "Database__SeedDemoData" to "false").use { limited ->
            limited.start()
            fun login(client: String) =
                limited.call("POST", "/api/users/login", "{}", headers = mapOf("X-Forwarded-For" to client))
            repeat(2) { assertNotEquals(429, login("203.0.113.1").status) }
            val refused = login("203.0.113.1").expect(429)
            assertTrue(refused.header("Retry-After").orEmpty().toInt() in 1..60)
            assertContains(refused.body, "Too many requests")
            assertNotEquals(429, login("203.0.113.2").status)
            assertEquals("[]", limited.call("GET", "/api/system/demo-personas").expect(200).body)
        }
    }

    @Test
    fun `is not ready while a schema is missing`(): Unit = runBlocking {
        HostFixture("Database__SeedDemoData" to "false").use { broken ->
            broken.start()
            // Readiness checks the schema name. Dropping its tables can deadlock with the running outbox workers.
            broken.test.database.executeScript("ALTER SCHEMA shipments RENAME TO shipments_unavailable")
            val ready = broken.call("GET", "/ready").expect(503)
            assertEquals("Unhealthy", ready.text("status"))
            assertContains(ready.body, "Schema missing")
            assertFalse("Schema check failed" in ready.body)
        }
    }
}
