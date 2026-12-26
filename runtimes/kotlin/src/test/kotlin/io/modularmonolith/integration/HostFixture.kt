package io.modularmonolith.integration

import io.modularmonolith.api.ApiHost
import io.modularmonolith.common.AppConfig
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.assertEquals

class HostResponse(private val response: HttpResponse<String>) {
    val status: Int get() = response.statusCode()
    val body: String get() = response.body()
    val json: JsonElement get() = Json.parseToJsonElement(body)

    fun header(name: String): String? = response.headers().firstValue(name).orElse(null)

    fun text(field: String): String = json.jsonObject.getValue(field).jsonPrimitive.content

    fun expect(expected: Int): HostResponse = also { assertEquals(expected, status, body) }
}

/** A complete application in this process on its own database, in Development with the demo accounts. */
class HostFixture(vararg variables: Pair<String, String>) : AutoCloseable {
    val test = TestDatabase()
    val host = ApiHost(
        AppConfig(
            mapOf(
                "DATABASE_URL" to test.url, "PORT" to "0", "ASPNETCORE_ENVIRONMENT" to "Development",
                "Database__SeedDemoData" to "true", "RateLimiting__AuthPermitLimit" to "10000",
            ) + variables,
        ),
    )
    private val http = HttpClient.newHttpClient()
    var port = 0
        private set

    suspend fun start(): HostFixture {
        host.start()
        port = host.port()
        return this
    }

    fun request(
        method: String,
        path: String,
        body: String? = null,
        token: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): HttpRequest {
        val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).method(
            method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody(),
        )
        if (body != null && "Content-Type" !in headers) builder.header("Content-Type", "application/json")
        token?.let { builder.header("Authorization", "Bearer $it") }
        headers.forEach { (name, value) -> builder.header(name, value) }
        return builder.build()
    }

    fun call(
        method: String,
        path: String,
        body: String? = null,
        token: String? = null,
        headers: Map<String, String> = emptyMap(),
    ) = HostResponse(http.send(request(method, path, body, token, headers), HttpResponse.BodyHandlers.ofString()))

    fun send(request: HttpRequest) = http.sendAsync(request, HttpResponse.BodyHandlers.ofString())

    fun login(email: String, password: String): String =
        call("POST", "/api/users/login", """{"email":"$email","password":"$password"}""").expect(200).text("accessToken")

    val admin: String by lazy { login("admin@example.com", "Demo!Admin123") }
    val buyer: String by lazy { login("buyer@example.com", "Demo!Buyer123") }

    override fun close() {
        http.shutdownNow()
        runBlocking { host.stop() }
        test.close()
    }
}
