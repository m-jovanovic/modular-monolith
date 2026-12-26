package io.modularmonolith.common.telemetry

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * The active W3C trace and span. It travels in the coroutine context, and is mirrored to a thread local while the
 * coroutine runs so that the log appender can read it.
 */
class TraceContext(val traceId: String, val spanId: String) :
    AbstractCoroutineContextElement(TraceContext), ThreadContextElement<TraceContext?> {

    val traceParent: String get() = "00-$traceId-$spanId-01"

    override fun updateThreadContext(context: CoroutineContext): TraceContext? = onThread.get().also { onThread.set(this) }

    override fun restoreThreadContext(context: CoroutineContext, oldState: TraceContext?) = onThread.set(oldState)

    companion object Key : CoroutineContext.Key<TraceContext> {
        private val HEADER = Regex("([0-9a-f]{2})-([0-9a-f]{32})-([0-9a-f]{16})-[0-9a-f]{2}", RegexOption.IGNORE_CASE)
        private val onThread = ThreadLocal<TraceContext?>()

        /** The trace of the coroutine that runs on this thread. Suspending code uses [current]. */
        fun ofThread(): TraceContext? = onThread.get()

        suspend fun current(): TraceContext? = currentCoroutineContext()[TraceContext]

        /** Reads a `traceparent` header, or null when it is missing or invalid. */
        fun parse(header: String?): TraceContext? {
            val (version, traceId, spanId) = HEADER.matchEntire(header?.trim().orEmpty())?.destructured ?: return null
            if (version.equals("ff", ignoreCase = true) || traceId.all { it == '0' } || spanId.all { it == '0' }) {
                return null
            }
            return TraceContext(traceId.lowercase(), spanId.lowercase())
        }
    }
}

/** The OTLP span kinds. */
enum class SpanKind(val otlpValue: Int) { INTERNAL(1), SERVER(2), PRODUCER(4), CONSUMER(5) }

/** A span in progress. Without a collector it only carries the trace context. */
class Span internal constructor(val context: TraceContext) {
    internal var error: String? = null
        private set

    fun recordError(failure: Throwable?) {
        error = failure?.message ?: "Error"
    }
}

class FinishedSpan(
    val context: TraceContext,
    val parentSpanId: String?,
    val name: String,
    val kind: SpanKind,
    val start: Instant,
    val end: Instant,
    val error: String?,
    val attributes: Map<String, String>,
)

fun interface SpanExporter {
    fun export(span: FinishedSpan)
}

object Tracing {
    /** Null when no collector is configured. */
    @Volatile
    var exporter: SpanExporter? = null
}

/**
 * Runs [block] in a new span. Its parent is [parent] (a `traceparent` value; an invalid one starts a new trace), or the
 * active span when that is null. An exception marks the span as failed and is rethrown.
 */
suspend fun <T> withSpan(
    name: String,
    kind: SpanKind,
    parent: String? = null,
    attributes: Map<String, String> = emptyMap(),
    block: suspend (Span) -> T,
): T {
    val parentContext = if (parent != null) TraceContext.parse(parent) else TraceContext.current()
    val span = Span(TraceContext(parentContext?.traceId ?: randomHex(16), randomHex(8)))
    val exporter = Tracing.exporter ?: return withContext(span.context) { block(span) }
    val start = Clock.System.now()
    try {
        return withContext(span.context) { block(span) }
    } catch (failure: Throwable) {
        if (failure !is CancellationException) span.recordError(failure)
        throw failure
    } finally {
        exporter.export(
            FinishedSpan(
                span.context, parentContext?.spanId, name, kind, start, Clock.System.now(), span.error, attributes,
            ),
        )
    }
}

private fun randomHex(bytes: Int): String = Random.nextBytes(bytes).toHexString()
