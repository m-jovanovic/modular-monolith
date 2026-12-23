package io.modularmonolith.unit

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.LoggingEvent
import com.sun.net.httpserver.HttpServer
import io.modularmonolith.common.TelemetrySettings
import io.modularmonolith.common.telemetry.Counter
import io.modularmonolith.common.telemetry.FinishedSpan
import io.modularmonolith.common.telemetry.Metrics
import io.modularmonolith.common.telemetry.OtlpExporter
import io.modularmonolith.common.telemetry.SpanKind
import io.modularmonolith.common.telemetry.TraceContext
import io.modularmonolith.common.telemetry.Tracing
import io.modularmonolith.common.telemetry.toOtlp
import io.modularmonolith.common.telemetry.withSpan
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class KernelTelemetryTests {
    private val received = ConcurrentLinkedQueue<Pair<String, String>>()
    private val collector = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            received += exchange.requestURI.path to exchange.requestBody.readBytes().decodeToString()
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        start()
    }
    private val url = "http://127.0.0.1:${collector.address.port}"

    @AfterTest
    fun close() {
        Tracing.exporter = null
        collector.stop(0)
    }

    private fun bodies(path: String) = received.filter { it.first == path }.joinToString { it.second }

    @Test
    fun `reads only valid traceparent headers`() {
        val trace = "0af7651916cd43dd8448eb211c80319c"
        assertEquals("00-$trace-b7ad6b7169203331-01", TraceContext.parse(" 00-${trace.uppercase()}-B7AD6B7169203331-00 ")?.traceParent)
        for (header in listOf(
            null, "", "00-x-y-01", "ff-$trace-b7ad6b7169203331-01", "00-${"0".repeat(32)}-b7ad6b7169203331-01",
            "00-$trace-${"0".repeat(16)}-01",
        )) {
            assertNull(TraceContext.parse(header), header)
        }
    }

    @Test
    fun `spans nest, follow a parent header and reach the thread`() = runBlocking {
        val finished = mutableListOf<FinishedSpan>()
        Tracing.exporter = { finished += it }
        val parent = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"
        withSpan("outer", SpanKind.SERVER, parent) { outer ->
            withContext(Dispatchers.Default) {
                assertEquals(outer.context.spanId, TraceContext.ofThread()?.spanId)
                withSpan("inner", SpanKind.INTERNAL) {}
            }
        }
        assertFailsWith<IllegalStateException> { withSpan("failed", SpanKind.INTERNAL, "junk") { error("boom") } }
        val (inner, outer, failed) = finished
        assertEquals(outer.context.spanId, inner.parentSpanId)
        assertEquals(outer.context.traceId, inner.context.traceId)
        assertEquals("b7ad6b7169203331", outer.parentSpanId)
        assertEquals("boom", failed.error)
        assertNull(failed.parentSpanId)
        assertNotEquals(outer.context.traceId, failed.context.traceId)

        Tracing.exporter = null
        withSpan("unexported", SpanKind.INTERNAL) {
            assertEquals(it.context.spanId, TraceContext.current()?.spanId)
            it.recordError(null)
        }
    }

    @Test
    fun `metrics are cumulative and stop recording without a collector`() {
        val metrics = Metrics()
        assertEquals(emptyList(), metrics.collect(Clock.System.now()))
        metrics.add(Counter.OUTBOX_DISPATCHED, 2, "context" to "A")
        metrics.add(Counter.OUTBOX_DISPATCHED, 3, "context" to "A")
        metrics.add(Counter.EVENTS_PUBLISHED, 1, "topic" to "t")
        metrics.recordRequest(0.003, "GET", 200, "/a")
        metrics.recordRequest(100.0, "GET", 200, "/a")
        metrics.recordRequest(0.2, "GET", 404, null)
        val collected = metrics.collect(Clock.System.now())
        assertEquals(
            listOf("eventbus.published", "outbox.dispatched", "http.server.request.duration"),
            collected.map { it.getValue("name").jsonPrimitive.content },
        )
        val json = collected.toString()
        assertContains(json, "\"asInt\":\"5\"")
        assertContains(json, "\"bucketCounts\":[\"1\",\"0\",\"0\",\"0\",\"0\",\"0\",\"0\",\"0\",\"0\",\"0\",\"0\",\"0\",\"0\",\"0\",\"1\"]")
        metrics.isRecording = false
        metrics.add(Counter.OUTBOX_DISPATCHED, 100, "context" to "A")
        metrics.recordRequest(1.0, "PUT", 204, null)
        assertContains(metrics.collect(Clock.System.now()).toString(), "\"asInt\":\"5\"")
    }

    @Test
    fun `exports spans, logs and metrics to an OTLP collector`() = runBlocking {
        val metrics = Metrics()
        val exporter = OtlpExporter(TelemetrySettings("svc", url, true, 100.milliseconds), metrics, "$url/v1/traces/")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        exporter.start(scope)
        metrics.add(Counter.OUTBOX_PARKED, 1, "context" to "A")
        assertFailsWith<IllegalStateException> {
            withSpan("broken-span", SpanKind.CONSUMER, attributes = mapOf("key" to "value")) { parent ->
                withSpan("child-span", SpanKind.PRODUCER) {
                    LoggerFactory.getLogger("kernel.test").error("from inside the span", IllegalArgumentException("why"))
                }
                error("failed ${parent.context.spanId}")
            }
        }
        withTimeout(10.seconds) { while (bodies("/v1/metrics").isEmpty()) delay(20.milliseconds) }
        // Queued when the exporter stops, so stopping must still send them.
        repeat(300) { withSpan("late-$it", SpanKind.INTERNAL) {} }
        exporter.stop()
        scope.cancel()

        val traces = bodies("/v1/traces")
        for (expected in listOf("broken-span", "child-span", "parentSpanId", "late-299", "\"code\":2", "\"service.name\"")) {
            assertContains(traces, expected)
        }
        val logs = bodies("/v1/logs")
        assertContains(logs, "from inside the span")
        assertContains(logs, "exception.type")
        assertContains(logs, "traceId")
        assertContains(bodies("/v1/metrics"), "outbox.parked")
        assertNull(Tracing.exporter)
    }

    @Test
    fun `an offline collector is ignored`() = runBlocking {
        collector.stop(0)
        val metrics = Metrics()
        metrics.add(Counter.OUTBOX_FAILED, 1)
        val exporter = OtlpExporter(TelemetrySettings("svc", url, true, 1.seconds), metrics, url)
        exporter.export(
            FinishedSpan(TraceContext("a", "b"), null, "n", SpanKind.INTERNAL, Clock.System.now(), Clock.System.now(), null, emptyMap()),
        )
        exporter.flush()
        exporter.exportMetrics()
        exporter.stop()
    }

    @Test
    fun `log levels map to OTLP severity numbers`() {
        val logger = LoggerFactory.getLogger("kernel.severity") as Logger
        val severities = listOf(Level.ERROR, Level.WARN, Level.INFO, Level.DEBUG).map { level ->
            val record: JsonObject = LoggingEvent("fqcn", logger, level, "message {}", null, arrayOf(1)).toOtlp(null)
            assertEquals("message 1", record.getValue("body").jsonObject.getValue("stringValue").jsonPrimitive.content)
            assertEquals(1, record.getValue("attributes").jsonArray.size)
            record.getValue("severityNumber").jsonPrimitive.content.toInt()
        }
        assertEquals(listOf(17, 13, 9, 5), severities)
        assertContains(Json.encodeToString(JsonObject.serializer(), LoggingEvent("f", logger, Level.INFO, "m", null, null).toOtlp(TraceContext("t", "s"))), "\"traceId\":\"t\"")
    }
}
