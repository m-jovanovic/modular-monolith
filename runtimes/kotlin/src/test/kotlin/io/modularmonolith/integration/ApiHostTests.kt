package io.modularmonolith.integration

import io.modularmonolith.api.ApiHost
import io.modularmonolith.common.AppConfig
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** Runs the complete application in this process. */
@NeedsPostgres
class ApiHostTests {
    private val test = TestDatabase()
    private val host = ApiHost(
        AppConfig(mapOf("DATABASE_URL" to test.url, "PORT" to "0", "ASPNETCORE_ENVIRONMENT" to "Development")),
    )
    private val http = HttpClient.newHttpClient()

    @AfterTest
    fun close() {
        http.close()
        runBlocking { host.stop() }
        test.close()
    }

    private suspend fun get(path: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:${host.port()}$path")).build(), HttpResponse.BodyHandlers.ofString(),
    )

    @Test
    fun `starts on an empty database and answers unmatched routes with problems`() = runBlocking {
        host.start()
        assertEquals(200, get("/ready").statusCode())
        val document = Json.parseToJsonElement(get("/openapi/v1.json").body()).jsonObject
        assertContains(document.getValue("paths").jsonObject.keys, "/api/catalog/products/{id}/price")

        val unknown = get("/nope")
        assertEquals(404, unknown.statusCode())
        assertContains(unknown.body(), "General.NotFound")
        val wrongMethod = get("/api/catalog/products/x/price")
        assertEquals(405, wrongMethod.statusCode())
        assertEquals("PUT", wrongMethod.headers().firstValue("Allow").orElse(""))

        test.database.executeScript("DROP TABLE catalog.products")
        val broken = get("/api/catalog/products")
        assertEquals(500, broken.statusCode())
        assertContains(broken.body(), "Server failure")
    }
}
