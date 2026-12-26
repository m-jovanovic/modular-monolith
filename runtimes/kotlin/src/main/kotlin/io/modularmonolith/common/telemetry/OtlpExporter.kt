package io.modularmonolith.common.telemetry

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import io.modularmonolith.common.TelemetrySettings
import io.modularmonolith.common.rethrowIfCancelled
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.toKotlinInstant

/**
 * Sends traces, logs and metrics to an OTLP/HTTP collector as OTLP JSON: spans and logs every second, metrics every
 * `OTEL_METRIC_EXPORT_INTERVAL`. When the collector is slow or offline records are dropped; requests never wait.
 */
class OtlpExporter(
    private val settings: TelemetrySettings,
    private val metrics: Metrics,
    tracesUrl: String,
) : SpanExporter {
    private val baseUrl = tracesUrl.trimEnd('/').removeSuffix("/v1/traces")
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
    private val spans = Channel<JsonObject>(BUFFER)
    private val logs = Channel<JsonObject>(BUFFER)
    private val appender = OtlpLogAppender()
    private var loop: Job? = null
    private val resource = JsonObject(
        mapOf(
            "attributes" to otlpAttributes(
                mapOf(
                    "service.name" to settings.serviceName,
                    "telemetry.sdk.language" to "kotlin",
                    "process.runtime.name" to "Kotlin ${KotlinVersion.CURRENT} on Java ${Runtime.version().feature()}",
                ),
            ),
        ),
    )

    fun start(scope: CoroutineScope) {
        (LoggerFactory.getILoggerFactory() as? LoggerContext)?.let { context ->
            appender.context = context
            appender.start()
            context.getLogger(Logger.ROOT_LOGGER_NAME).addAppender(appender)
        }
        Tracing.exporter = this
        loop = scope.launch {
            var lastMetrics = TimeSource.Monotonic.markNow()
            while (isActive) {
                delay(settings.metricInterval.coerceAtMost(1.seconds))
                flush()
                if (lastMetrics.elapsedNow() >= settings.metricInterval) {
                    lastMetrics = TimeSource.Monotonic.markNow()
                    exportMetrics()
                }
            }
        }
    }

    /** Stops the export loop and sends what is still queued. */
    suspend fun stop() {
        (LoggerFactory.getILoggerFactory() as? LoggerContext)?.getLogger(Logger.ROOT_LOGGER_NAME)?.detachAppender(appender)
        appender.stop()
        Tracing.exporter = null
        loop?.cancelAndJoin()
        flush()
        exportMetrics()
        http.close()
    }

    override fun export(span: FinishedSpan) {
        spans.trySend(span.toOtlp())
    }

    suspend fun flush() {
        while (true) {
            val batch = spans.takeAvailable().ifEmpty { break }
            post("/v1/traces", envelope("resourceSpans", "scopeSpans", "spans", batch))
        }
        while (true) {
            val batch = logs.takeAvailable().ifEmpty { break }
            post("/v1/logs", envelope("resourceLogs", "scopeLogs", "logRecords", batch))
        }
    }

    suspend fun exportMetrics() {
        val collected = metrics.collect(Clock.System.now())
        if (collected.isNotEmpty()) {
            post("/v1/metrics", envelope("resourceMetrics", "scopeMetrics", "metrics", collected))
        }
    }

    private fun Channel<JsonObject>.takeAvailable(): List<JsonObject> =
        generateSequence { tryReceive().getOrNull() }.take(BATCH).toList()

    private fun envelope(resources: String, scopes: String, records: String, batch: List<JsonObject>): JsonObject {
        val scope = JsonObject(mapOf("name" to JsonPrimitive("ModularMonolith.Kotlin.Telemetry")))
        val scoped = JsonObject(mapOf("scope" to scope, records to JsonArray(batch)))
        val resourced = JsonObject(mapOf("resource" to resource, scopes to JsonArray(listOf(scoped))))
        return JsonObject(mapOf(resources to JsonArray(listOf(resourced))))
    }

    private suspend fun post(path: String, payload: JsonObject) {
        try {
            val request = HttpRequest.newBuilder(URI(baseUrl + path))
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                .build()
            http.sendAsync(request, HttpResponse.BodyHandlers.discarding()).await()
        } catch (e: Exception) {
            // The collector may be offline in local development. Not logged, because the log would be exported too.
            e.rethrowIfCancelled()
        }
    }

    private fun FinishedSpan.toOtlp() = buildJsonObject {
        put("traceId", context.traceId)
        put("spanId", context.spanId)
        parentSpanId?.let { put("parentSpanId", it) }
        put("name", name)
        put("kind", kind.otlpValue)
        put("startTimeUnixNano", start.unixNanos())
        put("endTimeUnixNano", end.unixNanos())
        put("attributes", otlpAttributes(attributes))
        putJsonObject("status") {
            put("code", if (error == null) 1 else 2)
            error?.let { put("message", it) }
        }
    }

    /** Queues every log event, with the trace that is active on the logging thread. */
    private inner class OtlpLogAppender : AppenderBase<ILoggingEvent>() {
        override fun append(event: ILoggingEvent) {
            logs.trySend(event.toOtlp(TraceContext.ofThread()))
        }
    }

    private companion object {
        const val BUFFER = 4096
        const val BATCH = 256
    }
}

internal fun ILoggingEvent.toOtlp(trace: TraceContext?): JsonObject = buildJsonObject {
    val time = instant.toKotlinInstant().unixNanos()
    put("timeUnixNano", time)
    put("observedTimeUnixNano", time)
    put(
        "severityNumber",
        when {
            level.isGreaterOrEqual(Level.ERROR) -> 17
            level.isGreaterOrEqual(Level.WARN) -> 13
            level.isGreaterOrEqual(Level.INFO) -> 9
            else -> 5
        },
    )
    put("severityText", level.toString())
    put("body", JsonObject(mapOf("stringValue" to JsonPrimitive(formattedMessage))))
    put("attributes", otlpAttributes(buildMap {
        put("log.logger", loggerName)
        throwableProxy?.let {
            put("exception.type", it.className)
            put("exception.message", it.message.orEmpty())
        }
    }))
    trace?.let {
        put("traceId", it.traceId)
        put("spanId", it.spanId)
    }
}
