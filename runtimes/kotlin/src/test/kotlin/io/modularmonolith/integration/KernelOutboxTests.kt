package io.modularmonolith.integration

import io.modularmonolith.common.OutboxSettings
import io.modularmonolith.common.database.SchemaMigrations
import io.modularmonolith.common.domain.DomainEvent
import io.modularmonolith.common.domain.Entity
import io.modularmonolith.common.domain.newId
import io.modularmonolith.common.outbox.DomainEventHandler
import io.modularmonolith.common.outbox.DomainEventHandlers
import io.modularmonolith.common.outbox.Outbox
import io.modularmonolith.common.outbox.OutboxDiagnostics
import io.modularmonolith.common.outbox.OutboxProcessor
import io.modularmonolith.common.outbox.WakeupSignal
import io.modularmonolith.common.telemetry.SpanKind
import io.modularmonolith.common.telemetry.TraceContext
import io.modularmonolith.common.telemetry.withSpan
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

@Serializable
data class KernelCountedDomainEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val number: Int,
) : DomainEvent

/** Workers, competing processors, retry delay, retention and diagnostics of the outbox. */
@NeedsPostgres
class KernelOutboxTests {
    private class Counted : Entity() {
        fun count(number: Int) = raise(KernelCountedDomainEvent(newId(), Clock.System.now(), number))
    }

    private val test = TestDatabase()
    private val database = test.database
    private val wakeup = WakeupSignal()
    private val outbox = Outbox("catalog", database, wakeup)
    private val handlers = DomainEventHandlers()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        runBlocking { SchemaMigrations(database).apply("catalog") }
    }

    @AfterTest
    fun close() {
        scope.cancel()
        test.close()
    }

    private fun processor(
        retryDelay: Duration = Duration.ZERO,
        retentionDays: Int = 7,
        dispatchConcurrency: Int = 4,
        maxAttempts: Int = 10,
    ) = OutboxProcessor(
        "Catalog", "catalog", database,
        OutboxSettings(maxAttempts, retryDelay, retentionDays, dispatchConcurrency = dispatchConcurrency), wakeup, handlers,
    )

    private fun handle(block: suspend (KernelCountedDomainEvent) -> Unit) =
        handlers.on(DomainEventHandler<KernelCountedDomainEvent> { block(it) })

    private suspend fun raise(vararg numbers: Int) = database.transaction {
        outbox.saveEvents(*numbers.map { Counted().apply { count(it) } }.toTypedArray())
    }

    private suspend fun unprocessed() = database.query(
        "SELECT COUNT(*)::int AS n FROM catalog.outbox_messages WHERE processed_on_utc IS NULL",
    ) { it.int("n") }.single()

    private suspend fun until(condition: suspend () -> Boolean) =
        withTimeout(10.seconds) { while (!condition()) delay(10.milliseconds) }

    @Test
    fun `workers dispatch a backlog and then every new commit without waiting for the poll`() = runBlocking {
        val seen = ConcurrentHashMap<Int, AtomicInteger>()
        handle { seen.computeIfAbsent(it.number) { _ -> AtomicInteger() }.incrementAndGet() }
        raise(*IntArray(120) { it })
        val processor = processor()
        processor.start(scope, 4)
        assertFailsWith<IllegalStateException> { processor.start(scope, 1) }
        until { unprocessed() == 0 }
        val started = kotlin.time.TimeSource.Monotonic.markNow()
        repeat(5) { round ->
            raise(1000 + round)
            until { seen.containsKey(1000 + round) }
        }
        assertTrue(started.elapsedNow() < 5.seconds, "a commit wakes a worker")
        until { processor.isIdle() }
        assertEquals(125, seen.size)
        assertTrue(seen.values.all { it.get() == 1 }, "no message twice")
        processor.stop()
    }

    @Test
    fun `competing processors never dispatch the same message`() = runBlocking {
        val runs = ConcurrentLinkedQueue<Int>()
        handle {
            delay(1.milliseconds)
            runs += it.number
        }
        raise(*IntArray(100) { it })
        val claimed = List(4) { async(Dispatchers.Default) { processor().processBatch() } }.awaitAll()
        assertEquals(100, claimed.sum())
        assertEquals((0..99).toList(), runs.sorted())
    }

    @Test
    fun `with one message in flight they are handled in order`() = runBlocking {
        val runs = mutableListOf<Int>()
        handle { runs += it.number }
        repeat(10) { raise(it) }
        assertEquals(10, processor(dispatchConcurrency = 1).processBatch())
        assertEquals((0..9).toList(), runs)
    }

    @Test
    fun `a failed message waits for its retry delay and keeps the error`() = runBlocking {
        handle { error("x".repeat(5000)) }
        raise(1)
        val processor = processor(retryDelay = 10.minutes)
        assertEquals(1, processor.processBatch())
        assertEquals(0, processor.processBatch(), "not due yet")
        val failed = processor.failedMessages(10).single()
        assertFalse(failed.isParked)
        assertEquals(1900, failed.error.length)
        assertNotNull(failed.nextAttemptOnUtc)
        assertTrue(processor.isIdle(), "a failed message does not count as waiting")
        assertTrue(processor.retry(failed.id))
        assertFalse(processor.retry(newId()))
        assertEquals(1, processor.processBatch())
    }

    @Test
    fun `the handlers run in the trace that saved the event`() = runBlocking {
        val traces = mutableListOf<String?>()
        handle { traces += TraceContext.current()?.traceId }
        val saved = withSpan("request", SpanKind.SERVER) {
            raise(1)
            it.context.traceId
        }
        processor().processBatch()
        assertEquals(listOf<String?>(saved), traces)
    }

    @Test
    fun `an event without its own id and time takes those of its row`() = runBlocking {
        val events = mutableListOf<KernelCountedDomainEvent>()
        handle { events += it }
        val id = newId()
        database.execute(
            "INSERT INTO catalog.outbox_messages (id, type, content, occurred_on_utc) " +
                "VALUES (?, 'KernelCountedDomainEvent.v1', '{\"number\":7,\"id\":null}', '2026-01-02T00:00:00Z')",
            id,
        )
        processor().processBatch()
        assertEquals(KernelCountedDomainEvent(id, Instant.parse("2026-01-02T00:00:00Z"), 7), events.single())
    }

    @Test
    fun `stopping rolls the batch back so it is dispatched again`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var hang = true
        handle {
            if (hang) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        raise(1)
        val processor = processor()
        processor.start(scope, 2)
        started.await()
        withTimeout(5.seconds) { processor.stop() }
        assertEquals(1, unprocessed())
        assertTrue(processor.failedMessages(10).isEmpty(), "a shutdown is not a failure")
        hang = false
        assertEquals(1, processor.processBatch())
        assertEquals(0, unprocessed())
    }

    @Test
    fun `purges processed outbox and inbox rows after the retention period`() = runBlocking {
        database.executeScript(
            """
            INSERT INTO catalog.outbox_messages (id, type, content, occurred_on_utc, processed_on_utc)
            SELECT gen_random_uuid(), 'T', '{}', now(), now() - interval '8 days' FROM generate_series(1, 1001);
            INSERT INTO catalog.outbox_message_consumers SELECT id, 'h' FROM catalog.outbox_messages;
            INSERT INTO catalog.outbox_messages (id, type, content, occurred_on_utc, processed_on_utc)
            VALUES (gen_random_uuid(), 'T', '{}', now(), now());
            INSERT INTO catalog.inbox_messages VALUES (gen_random_uuid(), 'T', '{}', now(), now() - interval '8 days');
            """,
        )
        assertEquals(0, processor(retentionDays = 0).purgeExpired())
        assertEquals(1002, processor().purgeExpired())
        assertEquals(1, database.query("SELECT 1 FROM catalog.outbox_messages") { }.size)
        assertTrue(database.query("SELECT 1 FROM catalog.outbox_message_consumers") { }.isEmpty())
    }

    @Test
    fun `the first worker purges, and survives when the database fails it`() = runBlocking {
        database.executeScript("INSERT INTO catalog.inbox_messages VALUES (gen_random_uuid(), 'T', '{}', now(), now() - interval '8 days')")
        val purging = processor()
        purging.start(scope, 1)
        until { database.query("SELECT 1 FROM catalog.inbox_messages") { }.isEmpty() }
        purging.stop()

        val runs = AtomicInteger()
        handle { runs.incrementAndGet() }
        database.executeScript("ALTER TABLE catalog.outbox_messages RENAME TO away; ALTER TABLE catalog.inbox_messages RENAME TO gone")
        val broken = processor()
        broken.start(scope, 1)
        delay(300.milliseconds)
        database.executeScript("ALTER TABLE catalog.away RENAME TO outbox_messages")
        raise(1)
        until { runs.get() == 1 }
        broken.stop()
    }

    @Test
    fun `lists parked messages first and retries them in their module`() = runBlocking {
        handle { error("no") }
        raise(1)
        val processor = processor(maxAttempts = 1)
        processor.processBatch()
        database.execute(
            "INSERT INTO catalog.outbox_messages (id, type, content, occurred_on_utc, attempt_count) " +
                "VALUES (?, 'T', '{}', now(), 1)",
            newId(),
        )
        val diagnostics = OutboxDiagnostics(listOf(processor))
        val listed = diagnostics.failedMessages()
        assertEquals(2, listed.size)
        assertTrue(listed.all { it.module == "Catalog" && it.isParked })
        assertContains(listed.map { it.error }, "no")
        assertFalse(diagnostics.retry("other", listed.first().id))
        assertTrue(diagnostics.retry("CATALOG", listed.first().id))
    }
}
