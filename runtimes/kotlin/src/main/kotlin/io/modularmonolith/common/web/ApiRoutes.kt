package io.modularmonolith.common.web

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.queryString
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import io.ktor.util.AttributeKey
import io.modularmonolith.common.auth.AuthenticatedUser
import io.modularmonolith.common.auth.RequestAuthenticator
import java.net.URLDecoder
import java.nio.charset.CharacterCodingException

/** One endpoint, as the OpenAPI document lists it. A null [permission] means anyone may call it. */
class ApiRoute(val method: HttpMethod, val template: String, val permission: String?)

/**
 * Maps the endpoints of all modules. Every endpoint states the permission it needs, or null for an anonymous one, and
 * this class checks it before the handler runs: `401` without a valid token, `403` without the permission.
 * ```
 * get("/api/users/{id}", permission = "users:read") { getUser(uuid("id")).toReply() }
 * ```
 */
class ApiRoutes(
    private val routing: Route,
    private val authenticator: RequestAuthenticator,
    private val signInLimiter: RateLimiter,
    private val trustedProxies: TrustedProxies,
) {
    private val registered = mutableListOf<ApiRoute>()

    val all: List<ApiRoute> get() = registered

    fun get(template: String, permission: String?, handler: suspend ApiCall.() -> Reply) =
        map(HttpMethod.Get, template, permission, handler)

    fun post(template: String, permission: String?, handler: suspend ApiCall.() -> Reply) =
        map(HttpMethod.Post, template, permission, handler)

    fun put(template: String, permission: String?, handler: suspend ApiCall.() -> Reply) =
        map(HttpMethod.Put, template, permission, handler)

    fun delete(template: String, permission: String?, handler: suspend ApiCall.() -> Reply) =
        map(HttpMethod.Delete, template, permission, handler)

    /** An anonymous endpoint that checks a password: requests over the client's limit get `429` with `Retry-After`. */
    fun postSignIn(template: String, handler: suspend ApiCall.() -> Reply) = post(template, permission = null) {
        val retryAfter = signInLimiter.secondsUntilAllowed(clientIp(trustedProxies))
        if (retryAfter == null) handler() else HttpProblems.tooManyRequests(retryAfter)
    }

    private fun map(method: HttpMethod, template: String, permission: String?, handler: suspend ApiCall.() -> Reply) {
        registered += ApiRoute(method, template, permission)
        routing.route(template, method) {
            handle {
                call.attributes.put(ROUTE_TEMPLATE, template)
                call.send(answer(call, permission, handler))
            }
        }
    }

    private suspend fun answer(call: ApplicationCall, permission: String?, handler: suspend ApiCall.() -> Reply): Reply {
        var user: AuthenticatedUser? = null
        if (permission != null) {
            user = authenticator.authenticate(call.request.headers[HttpHeaders.Authorization])
                ?: return Reply(HttpStatusCode.Unauthorized)
            if (permission !in user.permissions) {
                return Reply(HttpStatusCode.Forbidden)
            }
        }
        if (!validQuery(call.request.queryString())) return HttpProblems.invalidJson
        return try {
            ApiCall(call, user, authenticator).handler()
        } catch (e: ReplyException) {
            e.reply
        }
    }

    /** Check the original bytes before URL decoding can replace invalid UTF-8 with U+FFFD. */
    private fun validQuery(raw: String): Boolean {
        if ('%' !in raw) return '\u0000' !in raw
        return try {
            // ISO-8859-1 maps each percent escape to one byte, without interpreting multibyte sequences.
            val bytes = URLDecoder.decode(raw, Charsets.ISO_8859_1).toByteArray(Charsets.ISO_8859_1)
            '\u0000' !in bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: CharacterCodingException) {
            false
        }
    }

    /** The answer to a request that matched no endpoint: `405` when its path exists for other methods, else `404`. */
    fun unmatched(path: String): Reply {
        val segments = path.split('/')
        val methods = registered.filter { it.matches(segments) }.map { it.method.value }.distinct()
        if (methods.isEmpty()) return HttpProblems.notFound
        val refusal = HttpProblems.methodNotAllowed
        return Reply(
            refusal.status, refusal.body, refusal.contentType, mapOf(HttpHeaders.Allow to methods.joinToString(", ")),
        )
    }

    private fun ApiRoute.matches(path: List<String>): Boolean {
        val expected = template.split('/')
        return expected.size == path.size && expected.zip(path).all { (part, segment) ->
            if (part.startsWith('{')) segment.isNotEmpty() else part == segment
        }
    }

    companion object {
        /** The template of the endpoint that ran, for metrics: the raw path would make a series for every id. */
        val ROUTE_TEMPLATE = AttributeKey<String>("RouteTemplate")
    }
}
