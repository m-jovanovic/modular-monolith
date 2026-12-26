package io.modularmonolith.integration

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@NeedsPostgres
class HostLifecycleTests {
    private fun HostFixture.firstProductId() = call("GET", "/api/catalog/products?status=Active").expect(200)
        .json.jsonObject.getValue("items").jsonArray.first().jsonObject.getValue("id").jsonPrimitive.content

    @Test
    fun `a request in flight finishes during shutdown`(): Unit = runBlocking {
        HostFixture().use { app ->
            app.start()
            val id = app.firstProductId()
            val request = app.request("PUT", "/api/catalog/products/$id/price", """{"unitPrice":1}""", app.admin)
            // The request waits for this row lock while the host is told to stop.
            val (response, stopping) = app.test.database.transaction {
                app.test.database.query("SELECT id FROM catalog.products WHERE id = ?::uuid FOR UPDATE", id) { }
                val response = app.send(request)
                delay(200.milliseconds)
                val stopping = launch(Dispatchers.IO) { app.host.stop() }
                delay(100.milliseconds)
                val late = app.call("GET", "/health").expect(503)
                assertEquals("close", late.header("Connection"))
                response to stopping
            }
            assertEquals(204, response.await().statusCode())
            stopping.join()
            assertFailsWith<IOException> { app.call("GET", "/health") }
        }
    }

    @Test
    fun `restarts on a database it already migrated and seeded`(): Unit = runBlocking {
        HostFixture().use { first ->
            first.start()
            HostFixture("DATABASE_URL" to first.test.url).use { second ->
                second.start()
                val categories = second.call("GET", "/api/catalog/categories").expect(200).json.jsonArray
                assertEquals(3, categories.size)
            }
        }
    }

    @Test
    fun `refuses to start when a table leaked into the public schema`(): Unit = runBlocking {
        HostFixture().use { app ->
            app.test.database.executeScript("CREATE TABLE public.leaked (id int)")
            assertContains(assertFailsWith<IllegalStateException> { app.start() }.message.orEmpty(), "leaked")
        }
    }

    @Test
    fun `sends its traces, logs and metrics to a collector`(): Unit = runBlocking {
        val received = ConcurrentLinkedQueue<Pair<String, String>>()
        val collector = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                received += exchange.requestURI.path to exchange.requestBody.readBytes().decodeToString()
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
            }
            start()
        }
        try {
            val app = HostFixture(
                "OTEL_EXPORTER_OTLP_ENDPOINT" to "http://127.0.0.1:${collector.address.port}",
                "FirstAdmin__Email" to "first@example.com", "FirstAdmin__Password" to "Secret!12345",
                "Outbox__Workers" to "64",
            )
            app.use {
                it.start()
                it.call("GET", "/api/catalog/products").expect(200)
            }
            fun body(path: String) = received.filter { it.first == path }.joinToString { it.second }
            withTimeout(5.seconds) { while (body("/v1/traces").isEmpty()) delay(20.milliseconds) }
            assertContains(body("/v1/traces"), "GET /api/catalog/products")
            assertContains(body("/v1/traces"), "inbox.consume")
            assertContains(body("/v1/metrics"), "http.server.request.duration")
            assertContains(body("/v1/metrics"), "outbox.dispatched")
            assertContains(body("/v1/logs"), "listens on port")
        } finally {
            collector.stop(0)
        }
    }

    @Test
    fun `runs without applying migrations`(): Unit = runBlocking {
        HostFixture("Database__ApplyMigrationsOnStartup" to "false", "Database__SeedDemoData" to "false").use { app ->
            app.start()
            app.call("GET", "/health").expect(200)
            app.call("GET", "/ready").expect(503)
        }
    }

    @Test
    fun `stops cleanly without ever starting`(): Unit = runBlocking {
        val app = HostFixture()
        assertFailsWith<IllegalStateException> { app.host.port() }
        val stop = async { app.host.stop() }
        stop.await()
        app.test.close()
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "APP_TEST_RABBITMQ_URL", matches = ".+")
    fun `runs on RabbitMQ`(): Unit = runBlocking {
        HostFixture(
            "EventBus__Transport" to "RabbitMq",
            "EventBus__RabbitMq__ConnectionString" to System.getenv("APP_TEST_RABBITMQ_URL"),
            "EventBus__RabbitMq__Exchange" to "host-${System.nanoTime()}",
        ).use { app ->
            app.start()
            assertEquals("rabbitmq", app.call("GET", "/api/system/architecture").expect(200).text("messagingTransport"))
        }
    }
}
