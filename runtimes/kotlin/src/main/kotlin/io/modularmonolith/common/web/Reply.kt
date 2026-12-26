package io.modularmonolith.common.web

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.modularmonolith.common.domain.DomainError
import io.modularmonolith.common.domain.FieldError
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.json.AppJson
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** What an endpoint answers. Build one with [ok], [created], [noContent], [problem] or [toReply]. */
class Reply(
    val status: HttpStatusCode,
    val body: String? = null,
    val contentType: ContentType = ContentType.Application.Json,
    val headers: Map<String, String> = emptyMap(),
)

inline fun <reified T> ok(value: T): Reply = Reply(HttpStatusCode.OK, AppJson.encodeToString(value))

inline fun <reified T> created(location: String, value: T): Reply =
    Reply(HttpStatusCode.Created, AppJson.encodeToString(value), headers = mapOf(HttpHeaders.Location to location))

fun noContent(): Reply = Reply(HttpStatusCode.NoContent)

/** Turns a use case's result into a reply: [onOk] for its value, or the problem details of its error. */
inline fun <T> Result<T>.toReply(onOk: (T) -> Reply): Reply = when (this) {
    is Ok -> onOk(value)
    is DomainError -> problem(this)
}

/** `200` with the value as JSON, or the problem. */
inline fun <reified T> Result<T>.toReply(): Reply = toReply { ok(it) }

/** `204`, or the problem. */
fun Result<Unit>.toNoContent(): Reply = toReply { noContent() }

/** An RFC 7807 body, the same in every runtime (conformance spec 5). */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
private class ProblemDetails(
    val type: String,
    val title: String,
    val status: Int,
    val detail: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val errors: List<ProblemError>? = null,
)

/** [type] is always 1, the number .NET gives its validation errors. */
@Serializable
private class ProblemError(val code: String, val description: String, val type: Int = 1)

private const val RFC_7231 = "https://tools.ietf.org/html/rfc7231#section-"
private const val RFC_9110 = "https://tools.ietf.org/html/rfc9110#section-"

fun problem(error: DomainError): Reply = when (error) {
    is DomainError.Validation -> problem(
        HttpStatusCode.BadRequest, "${RFC_7231}6.5.1", error.code, error.description,
        error.errors.map { ProblemError(it.code, it.description) },
    )
    is DomainError.Problem -> problem(HttpStatusCode.BadRequest, "${RFC_7231}6.5.1", error.code, error.description)
    is DomainError.NotFound -> problem(HttpStatusCode.NotFound, "${RFC_7231}6.5.4", error.code, error.description)
    is DomainError.Conflict -> problem(HttpStatusCode.Conflict, "${RFC_7231}6.5.8", error.code, error.description)
}

private fun problem(
    status: HttpStatusCode, type: String, title: String, detail: String, errors: List<ProblemError>? = null,
) = Reply(
    status,
    AppJson.encodeToString(ProblemDetails(type, title, status.value, detail, errors)),
    ContentType.Application.ProblemJson,
)

/** The problems that no use case returns. */
object HttpProblems {
    val invalidJson = problem(
        DomainError.Validation(
            listOf(FieldError("Request.InvalidJson", "The request body is not valid JSON for this endpoint.")),
        ),
    )
    val notFound = problem(
        HttpStatusCode.NotFound, "${RFC_9110}15.5.5", "General.NotFound", "The requested resource was not found.",
    )
    val methodNotAllowed = problem(
        HttpStatusCode.MethodNotAllowed, "${RFC_9110}15.5.6", "General.MethodNotAllowed",
        "The HTTP method is not allowed for this resource.",
    )
    val tooLarge = problem(
        HttpStatusCode.PayloadTooLarge, "${RFC_9110}15.5.14", "Request.TooLarge",
        "The request body is larger than $MAX_BODY_BYTES bytes.",
    )
    val unsupportedMediaType = problem(
        HttpStatusCode.UnsupportedMediaType, "${RFC_9110}15.5.16", "Request.UnsupportedMediaType",
        "The request body must be application/json.",
    )
    val serverFailure = problem(
        HttpStatusCode.InternalServerError, "https://datatracker.ietf.org/doc/html/rfc9110#section-15.6.1",
        "Server failure", "An unexpected error occurred while processing your request.",
    )

    fun serviceUnavailable(detail: String) =
        problem(HttpStatusCode.ServiceUnavailable, "${RFC_7231}6.6.4", "General.ServiceUnavailable", detail)

    fun tooManyRequests(retryAfterSeconds: Long): Reply {
        val body = problem(
            HttpStatusCode.TooManyRequests, "https://tools.ietf.org/html/rfc6585#section-4", "Too many requests",
            "Too many attempts. Try again later.",
        )
        return Reply(
            body.status, body.body, body.contentType, mapOf(HttpHeaders.RetryAfter to retryAfterSeconds.toString()),
        )
    }
}

internal suspend fun ApplicationCall.send(reply: Reply) {
    reply.headers.forEach { (name, value) -> response.header(name, value) }
    respondBytes(reply.body.orEmpty().encodeToByteArray(), reply.contentType.takeIf { reply.body != null }, reply.status)
}
