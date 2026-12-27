package io.modularmonolith.integration

import com.rabbitmq.client.ConnectionFactory
import io.modularmonolith.common.EventBusSettings
import io.modularmonolith.common.OutboxSettings
import io.modularmonolith.common.RabbitMqSettings
import io.modularmonolith.common.database.SchemaMigrations
import io.modularmonolith.common.domain.DomainEvent
import io.modularmonolith.common.domain.Entity
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.newId
import io.modularmonolith.common.eventbus.EventBus
import io.modularmonolith.common.eventbus.InMemoryEventBus
import io.modularmonolith.common.eventbus.IntegrationEvent
import io.modularmonolith.common.eventbus.RabbitMqEventBus
import io.modularmonolith.common.eventbus.SubscriptionDispatcher
import io.modularmonolith.common.eventbus.Subscriptions
import io.modularmonolith.common.inbox.Inbox
import io.modularmonolith.common.outbox.DomainEventHandler
import io.modularmonolith.common.outbox.DomainEventHandlers
import io.modularmonolith.common.outbox.Outbox
import io.modularmonolith.common.outbox.OutboxProcessor
import io.modularmonolith.common.outbox.WakeupSignal
import io.modularmonolith.unit.KernelPingedIntegrationEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

@Serializable
data class ThingHappenedDomainEvent(override val id: Uuid, override val occurredOnUtc: Instant, val what: String) :
    DomainEvent

@Serializable
data class ThingHappenedIntegrationEvent(override val id: Uuid, override val occurredOnUtc: Instant, val what: String) :
    IntegrationEvent

/** The outbox, the bus and the inbox together, on the real tables of the catalog schema. */
@NeedsPostgres
class MessagingTests {
    private class Thing : Entity() {
        fun happen(what: String) = raise(ThingHappenedDomainEvent(newId(), Clock.System.now(), what))
    }

    private val test = TestDatabase()
    private val database = test.database
    private val busSettings = EventBusSettings(initialRetryDelay = 1.milliseconds)
    private val subscriptions = Subscriptions()
    private val dispatcher = SubscriptionDispatcher(busSettings)
    private val wakeup = WakeupSignal()
    private val outbox = Outbox("catalog", database, wakeup)
    private val inbox = Inbox("catalog", database, subscriptions)
    private val handlers = DomainEventHandlers()

    init {
        runBlocking { SchemaMigrations(database).apply("catalog") }
    }

    @AfterTest
    fun close() = test.close()

    private fun processor(maxAttempts: Int = 10, retryDelay: Duration = Duration.ZERO) = OutboxProcessor(
        "Catalog", "catalog", database, OutboxSettings(maxAttempts, retryDelay), wakeup, handlers,
    )

    private suspend fun happen(what: String) = database.transaction { outbox.saveEvents(Thing().apply { happen(what) }) }

    private fun publishTo(bus: EventBus) = handlers.on(
        DomainEventHandler<ThingHappenedDomainEvent> {
            bus.publish(ThingHappenedIntegrationEvent(it.id, it.occurredOnUtc, it.what))
        },
    )

    @Test
    fun `an event reaches its subscriber exactly once`() = runBlocking {
        val bus = InMemoryEventBus(subscriptions, dispatcher, busSettings)
        publishTo(bus)
        val received = mutableListOf<ThingHappenedIntegrationEvent>()
        inbox.subscribe<ThingHappenedIntegrationEvent>("catalog.thing-happened") { received += it }
        bus.start()
        happen("a")
        assertEquals(1, processor().processBatch())
        assertEquals(0, processor().processBatch())
        assertEquals(listOf("a"), received.map { it.what })
        bus.publish(received.single())
        assertEquals(1, received.size, "the inbox skips an event it has seen")
        bus.stop()
        assertFailsWith<IllegalStateException> { bus.publish(received.single()) }
        Unit
    }

    @Test
    fun `an event is not written when its transaction rolls back`() = runBlocking {
        assertFailsWith<IllegalArgumentException> {
            database.transaction {
                happen("never")
                require(false)
            }
        }
        assertEquals(0, processor().processBatch())
    }

    @Test
    fun `a retry runs only the handlers that have not run, and the last failure parks the message`() = runBlocking {
        val first = AtomicInteger()
        val second = AtomicInteger()
        handlers.on(CountingHandler(first))
        handlers.on(FailingHandler(second))
        happen("b")
        val processor = processor(maxAttempts = 2)
        assertEquals(1, processor.processBatch())
        assertEquals(1, processor.processBatch())
        assertEquals(0, processor.processBatch(), "a parked message is not claimed")
        assertEquals(1, first.get())
        assertEquals(2, second.get())

        val failed = processor.failedMessages(10).single()
        assertTrue(failed.isParked)
        assertEquals(null, failed.nextAttemptOnUtc)
        assertEquals("not today", failed.error)
        assertTrue(processor.retry(failed.id))
        assertEquals(1, processor.failedMessages(10).single().attempts)
        assertEquals(1, processor.processBatch())
        assertEquals(1, first.get(), "a retry by an operator still skips the handler that ran")
    }

    @Test
    fun `an unknown wire type fails instead of being dropped`() = runBlocking {
        database.execute(
            "INSERT INTO catalog.outbox_messages (id, type, content, occurred_on_utc) VALUES (?, 'Nope', '{}', now())",
            newId(),
        )
        assertEquals(1, processor().processBatch())
        assertEquals("Unsupported outbox event type 'Nope'.", processor().failedMessages(10).single().error)
    }

    @Test
    fun `a failing subscriber is dead-lettered and rolled back, and can be replayed`() = runBlocking {
        val bus = InMemoryEventBus(subscriptions, dispatcher, busSettings)
        var fails = true
        val runs = AtomicInteger()
        inbox.subscribe<ThingHappenedIntegrationEvent>("catalog.thing-happened") {
            runs.incrementAndGet()
            check(!fails) { "broken" }
        }
        bus.start()
        val event = ThingHappenedIntegrationEvent(newId(), Clock.System.now(), "c")
        assertFailsWith<IllegalStateException> { bus.publish(event) }
        assertEquals(3, runs.get())
        val letter = dispatcher.deadLetters().single()
        assertEquals("broken", letter.errorMessage)
        assertTrue(dispatcher.replay(letter.id, "in-memory") !is Ok)
        fails = false
        assertIs<Ok<Unit>>(dispatcher.replay(letter.id, "in-memory"))
        assertEquals(emptyList(), dispatcher.deadLetters())
        assertEquals(null, dispatcher.replay(letter.id, "in-memory"))
        bus.stop()
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "APP_TEST_RABBITMQ_URL", matches = ".+")
    fun `RabbitMQ keeps an unrouted event retryable only when a subscriber is expected`() = runBlocking {
        val name = "catalog.test-${newId()}"
        val url = System.getenv("APP_TEST_RABBITMQ_URL")
        val bus = RabbitMqEventBus(RabbitMqSettings(url, name), 1, subscriptions, dispatcher)
        val received = CompletableDeferred<String>()
        inbox.subscribe<ThingHappenedIntegrationEvent>(name) { received.complete(it.what) }
        val processor = processor()
        publishTo(bus)
        ConnectionFactory().apply { setUri(url); virtualHost = "/" }.newConnection().use { connection ->
            val channel = connection.createChannel()
            bus.start()
            try {
                bus.publish(KernelPingedIntegrationEvent()) // No subscriber by design.
                channel.queueUnbind(name, name, "thing-happened")
                happen("retry")
                assertEquals(1, processor.processBatch())
                assertEquals(1, processor.failedMessages(10).single().attempts)

                channel.queueBind(name, name, "thing-happened")
                assertEquals(1, processor.processBatch())
                assertEquals("retry", withTimeout(10.seconds) { received.await() })
                assertTrue(processor.failedMessages(10).isEmpty())
            } finally {
                bus.stop()
                channel.queueDelete(name)
                channel.queueDelete("$name.dead-letter")
                channel.exchangeDelete(name)
                channel.exchangeDelete("$name.dead-letter")
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "APP_TEST_RABBITMQ_URL", matches = ".+")
    fun `RabbitMQ delivers, dead-letters and redrives`() = runBlocking {
        // Queues are durable and shared by name, so each run takes its own.
        val name = "catalog.test-${newId()}"
        val settings = RabbitMqSettings(System.getenv("APP_TEST_RABBITMQ_URL"), name)
        val bus = RabbitMqEventBus(settings, 4, subscriptions, dispatcher)
        var fails = true
        val runs = AtomicInteger()
        inbox.subscribe<ThingHappenedIntegrationEvent>(name) {
            runs.incrementAndGet()
            check(!fails) { "broken" }
        }
        bus.start()
        bus.publish(ThingHappenedIntegrationEvent(newId(), Clock.System.now(), "d"))
        withTimeout(10.seconds) { while (bus.deadLetterCount(name) != 1) delay(50.milliseconds) }
        assertEquals(3, runs.get())
        fails = false
        assertEquals(1, bus.redrive(name))
        withTimeout(10.seconds) { while (runs.get() != 4) delay(50.milliseconds) }
        withTimeout(10.seconds) { while (bus.deadLetterCount(name) != 0) delay(50.milliseconds) }
        bus.stop()
    }

    private class CountingHandler(private val runs: AtomicInteger) : DomainEventHandler<ThingHappenedDomainEvent> {
        override suspend fun handle(event: ThingHappenedDomainEvent) {
            runs.incrementAndGet()
        }
    }

    private class FailingHandler(private val runs: AtomicInteger) : DomainEventHandler<ThingHappenedDomainEvent> {
        override suspend fun handle(event: ThingHappenedDomainEvent) {
            runs.incrementAndGet()
            error("not today")
        }
    }
}
