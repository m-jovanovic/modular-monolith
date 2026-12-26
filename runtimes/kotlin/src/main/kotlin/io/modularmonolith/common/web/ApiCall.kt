package io.modularmonolith.common.web

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.utils.io.readBuffer
import io.modularmonolith.common.auth.AuthenticatedUser
import io.modularmonolith.common.auth.RequestAuthenticator
import io.modularmonolith.common.database.Paging
import io.modularmonolith.common.json.InvalidJsonException
import io.modularmonolith.common.json.RequestJson
import kotlinx.io.readByteArray
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.serializer
import java.nio.charset.CharacterCodingException
import kotlin.uuid.Uuid

const val MAX_BODY_BYTES = 1024 * 1024

/** Ends a request with [reply]; thrown by the reading functions of [ApiCall]. */
internal class ReplyException(val reply: Reply) : RuntimeException(null, null, false, false)

/** The request, as an endpoint reads it. Anything unreadable ends the request with the problem the spec fixes. */
class ApiCall(
    private val call: ApplicationCall,
    private val caller: AuthenticatedUser?,
    private val authenticator: RequestAuthenticator,
) {
    /** Who calls; only for endpoints that require a permission. */
    val user: AuthenticatedUser get() = checkNotNull(caller) { "This endpoint is anonymous and has no user." }

    /** An anonymous endpoint may show more data to callers with a permission. */
    suspend fun hasPermission(permission: String): Boolean {
        val authenticated = caller ?: authenticator.authenticate(header(HttpHeaders.Authorization)) ?: return false
        return permission in authenticated.permissions
    }

    fun path(name: String): String = checkNotNull(call.parameters[name]) { "The route has no {$name}." }

    /** A path id. One that is not a UUID names nothing, so it is `404`. */
    fun uuid(name: String): Uuid =
        path(name).trim().let(Uuid::parseHexDashOrNull) ?: throw ReplyException(HttpProblems.notFound)

    fun query(name: String): String? = call.request.queryParameters[name]

    fun queryText(name: String): String? = query(name)?.trim()?.ifEmpty { null }

    fun queryInt(name: String): Int? = parsed(name, String::toIntOrNull)

    fun queryUuid(name: String): Uuid? = parsed(name, Uuid::parseHexDashOrNull)

    fun queryBoolean(name: String): Boolean? = parsed(name) { it.lowercase().toBooleanStrictOrNull() }

    /** `page` and `pageSize`, clamped to what the API allows. */
    fun paging(): Paging = Paging.of(queryInt("page"), queryInt("pageSize"))

    fun header(name: String): String? = call.request.headers[name]

    internal fun clientIp(proxies: TrustedProxies): String = proxies.clientIp(
        call.request.local.remoteAddress,
        call.request.headers.getAll(HttpHeaders.XForwardedFor)?.joinToString(","),
    )

    /** Reads the JSON body with the rules of [RequestJson]. */
    suspend inline fun <reified T> body(): T = body(serializer<T>())

    suspend fun <T> body(deserializer: DeserializationStrategy<T>): T = decode(deserializer, readBody())

    /** Like [body], but a request without a body reads as [default]. */
    suspend inline fun <reified T> bodyOr(default: T): T = bodyOr(serializer<T>(), default)

    suspend fun <T> bodyOr(deserializer: DeserializationStrategy<T>, default: T): T {
        val body = readBody()
        return if (body.isBlank()) default else decode(deserializer, body)
    }

    private fun <T : Any> parsed(name: String, parse: (String) -> T?): T? {
        val value = queryText(name) ?: return null
        return parse(value) ?: throw ReplyException(HttpProblems.invalidJson)
    }

    private fun <T> decode(deserializer: DeserializationStrategy<T>, body: String): T = try {
        RequestJson.decode(deserializer, body)
    } catch (_: InvalidJsonException) {
        throw ReplyException(HttpProblems.invalidJson)
    }

    private suspend fun readBody(): String {
        if ((call.request.contentLength() ?: 0) > MAX_BODY_BYTES) {
            throw ReplyException(HttpProblems.tooLarge)
        }
        val bytes = call.receiveChannel().readBuffer(MAX_BODY_BYTES + 1L).readByteArray()
        if (bytes.size > MAX_BODY_BYTES) {
            throw ReplyException(HttpProblems.tooLarge)
        }
        if (bytes.isNotEmpty() && !isJson(call.request.contentType())) {
            throw ReplyException(HttpProblems.unsupportedMediaType)
        }
        return try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw ReplyException(HttpProblems.invalidJson)
        }
    }

    private fun isJson(type: ContentType) =
        type.match(ContentType.Application.Json) || type.contentSubtype.endsWith("+json", ignoreCase = true)
}
