package io.modularmonolith.api

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.isHandled
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import io.ktor.util.pipeline.PipelinePhase
import io.modularmonolith.common.rethrowIfCancelled
import io.modularmonolith.common.telemetry.Metrics
import io.modularmonolith.common.telemetry.SpanKind
import io.modularmonolith.common.telemetry.withSpan
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.HttpProblems
import io.modularmonolith.common.web.send
import org.slf4j.LoggerFactory
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

private val log = LoggerFactory.getLogger("io.modularmonolith.api.HttpPipeline")

/**
 * Lets the requests in progress finish at shutdown. Netty closes every connection as soon as its shutdown starts, so
 * the host has to wait for them before that. A request that arrives meanwhile is told to go elsewhere.
 */
class RequestDrain {
    private val active = MutableStateFlow(0)

    @Volatile
    private var isDraining = false

    /** Install first, so that it covers everything a request does. */
    fun install(application: Application) = application.intercept(ApplicationCallPipeline.Monitoring) {
        if (isDraining) {
            call.response.header(HttpHeaders.Connection, "close")
            call.send(HttpProblems.serviceUnavailable("The server is shutting down."))
            finish()
            return@intercept
        }
        active.update { it + 1 }
        try {
            proceed()
        } finally {
            active.update { it - 1 }
        }
    }

    /** Returns when no request is in progress, or after [limit]. */
    suspend fun drain(limit: Duration) {
        isDraining = true
        withTimeoutOrNull(limit) { active.first { it == 0 } }
        // The last response may still be on its way to the socket.
        delay(FLUSH_TIME)
    }

    private companion object {
        val FLUSH_TIME = 50.milliseconds
    }
}

/** Gives every request a span and a duration metric, and answers an unexpected exception with `500`. */
fun Application.traceRequests() = intercept(ApplicationCallPipeline.Monitoring) {
    val started = TimeSource.Monotonic.markNow()
    val method = call.request.httpMethod.value
    val path = call.request.path()
    // An empty value is no valid parent, so the request starts a new trace.
    val parent = call.request.headers["traceparent"].orEmpty()
    withSpan("$method $path", SpanKind.SERVER, parent, mapOf("http.request.method" to method, "url.path" to path)) {
        call.response.header("traceparent", it.context.traceParent)
        try {
            proceed()
        } catch (_: BadRequestException) {
            // Ktor could not decode the URL.
            call.send(HttpProblems.invalidJson)
        } catch (e: Exception) {
            e.rethrowIfCancelled()
            log.error("Unhandled exception on {} {}", method, path, e)
            it.recordError(e)
            if (!call.response.isCommitted) call.send(HttpProblems.serverFailure)
        }
        val status = call.response.status()?.value ?: 0
        val route = call.attributes.getOrNull(ApiRoutes.ROUTE_TEMPLATE)
        Metrics.global.recordRequest(started.elapsedNow().toDouble(DurationUnit.SECONDS), method, status, route)
    }
}

/** Lets browser pages of the configured origins read the responses. Another origin gets no CORS headers. */
fun Application.allowOrigins(origins: Set<String>) = intercept(ApplicationCallPipeline.Plugins) {
    val origin = call.request.headers[HttpHeaders.Origin] ?: return@intercept
    call.response.header(HttpHeaders.Vary, HttpHeaders.Origin)
    val isAllowed = origin in origins
    if (isAllowed) call.response.header(HttpHeaders.AccessControlAllowOrigin, origin)
    if (call.isPreflight()) {
        if (isAllowed) {
            call.response.header(HttpHeaders.AccessControlAllowMethods, "GET, POST, PUT, DELETE, OPTIONS")
            call.request.headers[HttpHeaders.AccessControlRequestHeaders]
                ?.let { call.response.header(HttpHeaders.AccessControlAllowHeaders, it) }
        }
        call.response.status(HttpStatusCode.NoContent)
        finish()
    }
}

private fun ApplicationCall.isPreflight() =
    request.httpMethod == HttpMethod.Options && HttpHeaders.AccessControlRequestMethod in request.headers

/** Answers a request that no endpoint handled with `404` or `405`, before Ktor does so with an empty body. */
fun Application.answerUnmatched(routes: ApiRoutes) {
    val unmatched = PipelinePhase("Unmatched")
    insertPhaseAfter(ApplicationCallPipeline.Call, unmatched)
    intercept(unmatched) {
        if (!call.isHandled) call.send(routes.unmatched(call.request.path()))
    }
}
