package io.modularmonolith.common.telemetry

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.LongAdder
import kotlin.time.Clock
import kotlin.time.Instant

/** The instruments, the same in every runtime. */
enum class Counter(val instrument: String, val unit: String) {
    OUTBOX_DISPATCHED("outbox.dispatched", "{message}"),
    OUTBOX_FAILED("outbox.failed", "{message}"),
    OUTBOX_PARKED("outbox.parked", "{message}"),
    EVENTS_PUBLISHED("eventbus.published", "{event}"),
    EVENTS_DELIVERED("eventbus.delivered", "{delivery}"),
    EVENTS_RETRIED("eventbus.retried", "{delivery}"),
    EVENTS_DEAD_LETTERED("eventbus.dead_lettered", "{delivery}"),
}

/** The process-wide metrics, rendered as OTLP JSON with cumulative temporality. */
class Metrics {
    private data class Series(val counter: Counter, val attributes: Map<String, String>)

    private class Histogram {
        var count = 0L
        var sum = 0.0
        val buckets = LongArray(DURATION_BOUNDS.size + 1)

        @Synchronized
        fun record(seconds: Double) {
            count++
            sum += seconds
            val bucket = DURATION_BOUNDS.indexOfFirst { seconds <= it }
            buckets[if (bucket < 0) DURATION_BOUNDS.size else bucket]++
        }
    }

    private val startedAt = Clock.System.now()
    private val counters = ConcurrentHashMap<Series, LongAdder>()
    private val requestDurations = ConcurrentHashMap<Map<String, String>, Histogram>()

    /** Turned off when there is no collector, because nothing would read the values. */
    @Volatile
    var isRecording: Boolean = true

    fun add(counter: Counter, count: Long, vararg attributes: Pair<String, String>) {
        if (isRecording) {
            counters.computeIfAbsent(Series(counter, attributes.toMap())) { LongAdder() }.add(count)
        }
    }

    /** `http.server.request.duration`; [route] is the route template, never the raw path. */
    fun recordRequest(seconds: Double, method: String, status: Int, route: String?) {
        if (isRecording) {
            val attributes = buildMap {
                put("http.request.method", method)
                put("http.response.status_code", status.toString())
                route?.let { put("http.route", it) }
            }
            requestDurations.computeIfAbsent(attributes) { Histogram() }.record(seconds)
        }
    }

    /** Every instrument that has a value, as OTLP JSON `metrics`, sorted by name. */
    fun collect(now: Instant): List<JsonObject> {
        val sums = counters.entries.groupBy { it.key.counter }.toSortedMap(compareBy { it.instrument })
            .map { (counter, series) ->
                buildJsonObject {
                    put("name", counter.instrument)
                    put("unit", counter.unit)
                    putJsonObject("sum") {
                        put("aggregationTemporality", CUMULATIVE)
                        put("isMonotonic", true)
                        put("dataPoints", JsonArray(series.map { (key, value) ->
                            dataPoint(key.attributes, now) { put("asInt", value.sum().toString()) }
                        }))
                    }
                }
            }
        return if (requestDurations.isEmpty()) sums else sums + requestDuration(now)
    }

    private fun requestDuration(now: Instant) = buildJsonObject {
        put("name", "http.server.request.duration")
        put("unit", "s")
        putJsonObject("histogram") {
            put("aggregationTemporality", CUMULATIVE)
            put("dataPoints", JsonArray(requestDurations.map { (attributes, histogram) ->
                synchronized(histogram) {
                    dataPoint(attributes, now) {
                        put("count", histogram.count.toString())
                        put("sum", histogram.sum)
                        putJsonArray("bucketCounts") { histogram.buckets.forEach { add(it.toString()) } }
                        putJsonArray("explicitBounds") { DURATION_BOUNDS.forEach { add(it) } }
                    }
                }
            }))
        }
    }

    private fun dataPoint(
        attributes: Map<String, String>,
        now: Instant,
        value: JsonObjectBuilder.() -> Unit,
    ) = buildJsonObject {
        put("attributes", otlpAttributes(attributes))
        put("startTimeUnixNano", startedAt.unixNanos())
        put("timeUnixNano", now.unixNanos())
        value()
    }

    companion object {
        private const val CUMULATIVE = 2

        /** The OpenTelemetry semantic-convention buckets for request durations, in seconds. */
        private val DURATION_BOUNDS =
            listOf(0.005, 0.01, 0.025, 0.05, 0.075, 0.1, 0.25, 0.5, 0.75, 1.0, 2.5, 5.0, 7.5, 10.0)

        val global = Metrics()
    }
}

/** OTLP JSON carries 64-bit integers as strings. */
internal fun Instant.unixNanos(): String = (epochSeconds * 1_000_000_000L + nanosecondsOfSecond).toString()

internal fun otlpAttributes(attributes: Map<String, String>): JsonArray =
    JsonArray(attributes.map { (key, value) -> otlpAttribute(key, value) })

private fun otlpAttribute(key: String, value: String) = buildJsonObject {
    put("key", key)
    put("value", JsonObject(mapOf("stringValue" to JsonPrimitive(value))))
}
