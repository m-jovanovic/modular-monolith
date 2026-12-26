package io.modularmonolith.common.outbox

import io.modularmonolith.common.OutboxSettings
import io.modularmonolith.common.database.Database
import io.modularmonolith.common.database.Row
import io.modularmonolith.common.database.qualified
import io.modularmonolith.common.database.textArray
import io.modularmonolith.common.database.uuidArray
import io.modularmonolith.common.rethrowIfCancelled
import io.modularmonolith.common.telemetry.Counter
import io.modularmonolith.common.telemetry.Metrics
import io.modularmonolith.common.telemetry.SpanKind
import io.modularmonolith.common.telemetry.withSpan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

/** An unprocessed message whose last dispatch failed. A parked one used up its attempts and waits for an operator. */
@Serializable
data class FailedOutboxMessage(
    val id: Uuid,
    val module: String,
    val type: String,
    val occurredOnUtc: Instant,
    val attempts: Int,
    val isParked: Boolean,
    val nextAttemptOnUtc: Instant?,
    val error: String,
)

/**
 * Dispatches one module's outbox with several competing workers. A batch is claimed with `FOR UPDATE SKIP LOCKED`, so
 * workers and app instances never dispatch the same row. A failed row records its error and is due again after the
 * retry delay; one that used up its attempts stays parked. Only registered `<EventName>.v1` rows are dispatched.
 *
 * A commit wakes one idle worker, and a worker that claims a full batch wakes one more before it dispatches, so the
 * number of busy workers follows the backlog. Only the first worker also polls every two seconds and runs the hourly
 * purge; the others wait for a pulse, so idle workers add no database load.
 */
class OutboxProcessor internal constructor(
    val moduleName: String,
    schema: String,
    private val database: Database,
    private val settings: OutboxSettings,
    private val wakeup: WakeupSignal,
    private val handlers: DomainEventHandlers,
) {
    private class Message(
        val id: Uuid,
        val type: String,
        val content: String,
        val traceParent: String?,
        val occurredOnUtc: Instant,
        val attempts: Int,
    )

    /** What one message writes back: the handlers that ran, and the error when one failed. */
    private class Outcome(val message: Message, val handlersThatRan: List<String>, val error: String?)

    private val context = "${moduleName}DbContext"
    private val messages = qualified(schema, "outbox_messages")
    private val consumers = qualified(schema, "outbox_message_consumers")
    private val purgeStatements = listOf(
        purgeSql(messages, consumers, "outbox_message_id"),
        purgeSql(qualified(schema, "inbox_messages"), qualified(schema, "inbox_message_consumers"), "inbox_message_id"),
    )
    private val activeBatches = AtomicInteger()
    private var workers: List<Job> = emptyList()

    fun start(scope: CoroutineScope, workerCount: Int) {
        check(workers.isEmpty()) { "The $moduleName outbox has already started." }
        workers = List(workerCount) { index ->
            scope.launch { if (index == 0) pollAndPurge(workerCount) else dispatchOnPulse(workerCount) }
        }
    }

    /** Cancels the workers. A batch in progress rolls back and is dispatched again after a restart. */
    suspend fun stop() {
        workers.forEach { it.cancel() }
        workers.joinAll()
    }

    private suspend fun pollAndPurge(workerCount: Int): Nothing {
        var lastPurge: TimeSource.Monotonic.ValueTimeMark? = null
        while (true) {
            drain(workerCount)
            if (lastPurge == null || lastPurge.elapsedNow() >= PURGE_INTERVAL) {
                purgeQuietly()
                lastPurge = TimeSource.Monotonic.markNow()
            }
            wakeup.awaitAtMost(FALLBACK_POLL)
        }
    }

    private suspend fun dispatchOnPulse(workerCount: Int): Nothing {
        while (true) {
            drain(workerCount)
            wakeup.await()
        }
    }

    /** Dispatches batches until one is not full. A failure ends this round only; the worker keeps running. */
    private suspend fun drain(workerCount: Int) {
        try {
            do {
                val claimed = processBatch(workerCount)
            } while (claimed == BATCH_SIZE)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.warn("Outbox cycle for {} failed; will retry.", moduleName, e)
        }
    }

    /** Claims and dispatches one batch; returns how many messages it claimed. */
    suspend fun processBatch(workerCount: Int = 1): Int {
        activeBatches.incrementAndGet()
        try {
            return database.transaction {
                val batch = claim()
                if (batch.size == BATCH_SIZE && workerCount > 1) {
                    // More messages are probably waiting: let an idle worker claim the next batch meanwhile.
                    wakeup.pulse()
                }
                val handledBefore = handledBefore(batch)
                complete(database.outsideTransaction { dispatchAll(batch, handledBefore) })
                batch.size
            }
        } finally {
            activeBatches.decrementAndGet()
        }
    }

    private suspend fun claim(): List<Message> = database.query(
        """
        SELECT id, type, content, trace_parent, occurred_on_utc, attempt_count FROM $messages
        WHERE processed_on_utc IS NULL AND attempt_count < ?
          AND (next_attempt_on_utc IS NULL OR next_attempt_on_utc <= now())
        ORDER BY occurred_on_utc, id LIMIT ? FOR UPDATE SKIP LOCKED
        """,
        settings.maxAttempts, BATCH_SIZE,
    ) { row ->
        Message(
            id = row.uuid("id"),
            type = row.string("type"),
            content = row.string("content"),
            traceParent = row.stringOrNull("trace_parent"),
            occurredOnUtc = row.instant("occurred_on_utc"),
            attempts = row.int("attempt_count"),
        )
    }

    /** The handlers that an earlier attempt already ran, per message. Only a retried message can have any. */
    private suspend fun handledBefore(batch: List<Message>): Map<Uuid, Set<String>> {
        val retried = batch.filter { it.attempts > 0 }.map { it.id }
        if (retried.isEmpty()) return emptyMap()
        return database.query(
            "SELECT outbox_message_id, name FROM $consumers WHERE outbox_message_id = ANY(?)", uuidArray(retried),
        ) { it.uuid("outbox_message_id") to it.string("name") }
            .groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
    }

    /**
     * Starts the messages in claim order with at most `dispatchConcurrency` in flight, so 1 finishes each message
     * before it starts the next. The handlers use connections of their own, outside this batch's transaction.
     */
    private suspend fun dispatchAll(batch: List<Message>, handledBefore: Map<Uuid, Set<String>>): List<Outcome> {
        val next = AtomicInteger()
        return coroutineScope {
            List(settings.dispatchConcurrency.coerceAtMost(batch.size)) {
                async {
                    generateSequence { batch.getOrNull(next.getAndIncrement()) }.toOutcomes(handledBefore)
                }
            }.awaitAll().flatten()
        }
    }

    private suspend fun Sequence<Message>.toOutcomes(handledBefore: Map<Uuid, Set<String>>): List<Outcome> {
        val outcomes = mutableListOf<Outcome>()
        for (message in this) {
            outcomes += dispatch(message, handledBefore[message.id].orEmpty())
        }
        return outcomes
    }

    /** Runs every handler that has not handled the message yet, in order, and stops at the first that fails. */
    private suspend fun dispatch(message: Message, handledBefore: Set<String>): Outcome = withSpan(
        "outbox.dispatch $context",
        SpanKind.PRODUCER,
        message.traceParent,
        mapOf(
            "messaging.outbox.context" to context,
            "messaging.message.id" to message.id.toString(),
            "messaging.domain_event.type" to message.type,
        ),
    ) { span ->
        val ran = mutableListOf<String>()
        try {
            val type = handlers.typeOf(message.type)
            val event = type.read(message.content, message.id, message.occurredOnUtc)
            for (handler in type.handlers) {
                if (handler.name !in handledBefore) {
                    handler.handle(event)
                    ran += handler.name
                }
            }
            Outcome(message, ran, null)
        } catch (e: Exception) {
            e.rethrowIfCancelled()
            span.recordError(e)
            Outcome(message, ran, (e.message ?: e.javaClass.simpleName).take(MAX_ERROR_LENGTH))
        }
    }

    /**
     * The batch commits as one transaction, so what its messages write back is written once at the end instead of
     * after every message.
     */
    private suspend fun complete(outcomes: List<Outcome>) {
        val (failed, succeeded) = outcomes.partition { it.error != null }
        failed.forEach { recordFailure(it.message, it.error.orEmpty()) }
        val handled = outcomes.flatMap { outcome -> outcome.handlersThatRan.map { outcome.message.id to it } }
        if (succeeded.isNotEmpty() || handled.isNotEmpty()) {
            database.execute(
                """
                WITH handled AS (
                    INSERT INTO $consumers (outbox_message_id, name) SELECT * FROM unnest(?, ?)
                    ON CONFLICT (outbox_message_id, name) DO NOTHING
                )
                UPDATE $messages SET processed_on_utc = now(), error = NULL, next_attempt_on_utc = NULL
                WHERE id = ANY(?)
                """,
                uuidArray(handled.map { it.first }),
                textArray(handled.map { it.second }),
                uuidArray(succeeded.map { it.message.id }),
            )
        }
        if (succeeded.isNotEmpty()) {
            Metrics.global.add(Counter.OUTBOX_DISPATCHED, succeeded.size.toLong(), "context" to context)
        }
    }

    private suspend fun recordFailure(message: Message, error: String) {
        val attempt = message.attempts + 1
        Metrics.global.add(Counter.OUTBOX_FAILED, 1, "context" to context)
        if (attempt >= settings.maxAttempts) {
            Metrics.global.add(Counter.OUTBOX_PARKED, 1, "context" to context)
            log.error("Outbox message {} ({}) in {} exhausted {} attempts and stays parked: {}",
                message.id, message.type, moduleName, attempt, error)
        } else {
            log.warn("Outbox message {} ({}) in {} failed attempt {}/{}: {}",
                message.id, message.type, moduleName, attempt, settings.maxAttempts, error)
        }
        database.execute(
            """
            UPDATE $messages SET attempt_count = attempt_count + 1, error = ?,
                next_attempt_on_utc = now() + make_interval(secs => ?)
            WHERE id = ?
            """,
            error, settings.retryDelay.toDouble(DurationUnit.SECONDS), message.id,
        )
    }

    /** True when no message waits for a dispatch that has not failed yet, and no batch is in progress. */
    suspend fun isIdle(): Boolean = activeBatches.get() == 0 &&
        !database.isTrue("SELECT EXISTS (SELECT 1 FROM $messages WHERE processed_on_utc IS NULL AND attempt_count = 0)")

    /** Unprocessed messages with a failed attempt: parked ones first, then newest first. */
    suspend fun failedMessages(limit: Int): List<FailedOutboxMessage> = database.query(
        """
        SELECT id, type, occurred_on_utc, attempt_count, next_attempt_on_utc, COALESCE(error, '') AS error
        FROM $messages WHERE processed_on_utc IS NULL AND attempt_count > 0
        ORDER BY (attempt_count >= ?) DESC, occurred_on_utc DESC, id DESC LIMIT ?
        """,
        settings.maxAttempts, limit, map = ::toFailedMessage,
    )

    private fun toFailedMessage(row: Row): FailedOutboxMessage {
        val attempts = row.int("attempt_count")
        val isParked = attempts >= settings.maxAttempts
        return FailedOutboxMessage(
            id = row.uuid("id"),
            module = moduleName,
            type = row.string("type"),
            occurredOnUtc = row.instant("occurred_on_utc"),
            attempts = attempts,
            isParked = isParked,
            nextAttemptOnUtc = row.instantOrNull("next_attempt_on_utc").takeUnless { isParked },
            error = row.string("error"),
        )
    }

    /**
     * Makes a failed message due now and wakes a worker; false when there is no such message. The attempt count stays
     * above zero, so the handlers that already ran are still skipped.
     */
    suspend fun retry(messageId: Uuid): Boolean {
        val updated = database.execute(
            """
            UPDATE $messages SET attempt_count = LEAST(1, ? - 1), next_attempt_on_utc = NULL
            WHERE id = ? AND processed_on_utc IS NULL AND attempt_count > 0
            """,
            settings.maxAttempts, messageId,
        )
        if (updated > 0) wakeup.pulse()
        return updated > 0
    }

    private suspend fun purgeQuietly() {
        try {
            val purged = purgeExpired()
            if (purged > 0) log.info("Purged {} expired outbox and inbox messages of {}.", purged, moduleName)
        } catch (e: Exception) {
            e.rethrowIfCancelled()
            log.warn("Purging expired messages of {} failed.", moduleName, e)
        }
    }

    /** Deletes processed outbox and inbox messages older than the retention period, in batches; returns how many. */
    suspend fun purgeExpired(): Int {
        if (settings.retentionDays <= 0) return 0
        var purged = 0
        for (sql in purgeStatements) {
            do {
                val deleted = database.queryOne(sql, settings.retentionDays) { it.int("deleted") } ?: 0
                purged += deleted
            } while (deleted == PURGE_BATCH_SIZE)
        }
        return purged
    }

    private companion object {
        const val BATCH_SIZE = 25
        const val PURGE_BATCH_SIZE = 1000
        const val MAX_ERROR_LENGTH = 1900
        val FALLBACK_POLL = 2.seconds
        val PURGE_INTERVAL = 1.hours
        val log = LoggerFactory.getLogger(OutboxProcessor::class.java)

        fun purgeSql(messages: String, consumers: String, foreignKey: String) = """
            WITH expired AS (
                DELETE FROM $messages WHERE id IN (
                    SELECT id FROM $messages WHERE processed_on_utc < now() - make_interval(days => ?)
                    ORDER BY processed_on_utc LIMIT $PURGE_BATCH_SIZE
                ) RETURNING id
            ), consumers AS (DELETE FROM $consumers WHERE $foreignKey IN (SELECT id FROM expired))
            SELECT COUNT(*)::int AS deleted FROM expired
            """
    }
}
