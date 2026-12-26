package io.modularmonolith.unit

import io.modularmonolith.common.EventBusSettings
import io.modularmonolith.common.RabbitMqSettings
import io.modularmonolith.common.domain.DomainError
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.newId
import io.modularmonolith.common.eventbus.BrokerUnavailableException
import io.modularmonolith.common.eventbus.EventBusDiagnostics
import io.modularmonolith.common.eventbus.InMemoryEventBus
import io.modularmonolith.common.eventbus.IntegrationEvent
import io.modularmonolith.common.eventbus.RabbitMqEventBus
import io.modularmonolith.common.eventbus.Subscription
import io.modularmonolith.common.eventbus.SubscriptionDispatcher
import io.modularmonolith.common.eventbus.Subscriptions
import io.modularmonolith.common.eventbus.topic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

@Serializable
data class KernelPingedIntegrationEvent(
    override val id: Uuid = newId(),
    override val occurredOnUtc: Instant = Clock.System.now(),
) : IntegrationEvent

class KernelEventBusTests {
    private val settings = EventBusSettings(initialRetryDelay = 1.milliseconds, consumerConcurrency = 2)
    private val subscriptions = Subscriptions()
    private val dispatcher = SubscriptionDispatcher(settings)

    private fun subscribe(name: String, handle: suspend (IntegrationEvent) -> Unit) = subscriptions.add(
        Subscription(name, "kernel-pinged", "KernelPingedIntegrationEvent", "Handler", KernelPingedIntegrationEvent.serializer(), handle),
    )

    private fun bus(timeout: kotlin.time.Duration = 10.seconds) =
        InMemoryEventBus(subscriptions, dispatcher, settings, timeout)

    private suspend fun failure(block: suspend () -> Unit): String =
        assertFailsWith<IllegalStateException> { block() }.message.orEmpty()

    @Test
    fun `subscriptions are unique and frozen at the start`() {
        subscribe("a") {}
        assertFailsWith<IllegalStateException> { subscribe("a") {} }
        assertTrue(subscriptions.forTopic("kernel-pinged").isEmpty())
        subscriptions.freeze()
        assertFailsWith<IllegalStateException> { subscribe("b") {} }
        assertEquals("a", subscriptions.forTopic("kernel-pinged").single().name)
        assertNull(subscriptions.byName("b"))
        assertEquals("kernel-pinged", KernelPingedIntegrationEvent().topic)
    }

    @Test
    fun `every subscriber gets every event, many publishers at once`() = runBlocking {
        val first = AtomicInteger()
        val second = AtomicInteger()
        subscribe("a") { first.incrementAndGet() }
        subscribe("b") { second.incrementAndGet() }
        val bus = bus()
        assertContains(failure { bus.publish(KernelPingedIntegrationEvent()) }, "has not started")
        assertEquals(0, bus.pendingCount("a"))
        bus.start()
        assertFailsWith<IllegalStateException> { bus.start() }
        coroutineScope { List(200) { async { bus.publish(KernelPingedIntegrationEvent()) } }.awaitAll() }
        assertEquals(200, first.get())
        assertEquals(200, second.get())
        assertEquals(0, bus.pendingCount("a"))
        assertEquals(0, bus.deadLetterCount("a"))
        assertEquals(0, bus.redrive("a"))

        val diagnostics = EventBusDiagnostics(bus, subscriptions, dispatcher)
        val snapshot = diagnostics.snapshot()
        assertEquals("in-memory", diagnostics.transportName)
        assertEquals(200, snapshot.totalPublished)
        assertEquals(400, snapshot.totalDelivered)
        assertEquals(listOf("a", "b"), snapshot.subscriptions.map { it.subscriptionName })
        assertTrue(diagnostics.isIdle())
        assertEquals(0, diagnostics.redrive("a"))
        assertNull(diagnostics.redrive("unknown"))
        assertNull(diagnostics.replay(Uuid.NIL))
        bus.stop()
        assertContains(failure { bus.publish(KernelPingedIntegrationEvent()) }, "stopped")
    }

    @Test
    fun `a delivery is retried, dead-lettered and can be replayed`() = runBlocking {
        val runs = AtomicInteger()
        var failures = Int.MAX_VALUE
        subscribe("a") { if (runs.incrementAndGet() <= failures) throw UnsupportedOperationException() }
        val bus = bus()
        bus.start()
        val event = KernelPingedIntegrationEvent()
        assertContains(failure { bus.publish(event) }, "dead-lettered")
        assertFailsWith<IllegalStateException> { bus.publish(event) }
        assertEquals(6, runs.get())

        val diagnostics = EventBusDiagnostics(bus, subscriptions, dispatcher)
        val letter = diagnostics.deadLetters().single()
        assertEquals("UnsupportedOperationException", letter.errorMessage)
        assertEquals(3, letter.attempts)
        assertEquals(event.id, letter.eventId)
        val refused = assertIs<DomainError.Conflict>(diagnostics.replay(letter.id))
        assertEquals("EventBus.ReplayFailed", refused.code)
        assertEquals(letter.id, diagnostics.deadLetters().single().id, "the id stays valid for another replay")
        failures = 0
        assertIs<Ok<Unit>>(diagnostics.replay(letter.id))
        assertTrue(diagnostics.deadLetters().isEmpty())
        val snapshot = diagnostics.snapshot()
        assertEquals(6, snapshot.totalRetried)
        assertEquals(3, snapshot.totalDeadLettered)
        bus.stop()
    }

    @Test
    fun `a handler that hangs fails the publish`() = runBlocking {
        subscribe("a") { awaitCancellation() }
        val bus = bus(timeout = 100.milliseconds)
        bus.start()
        assertContains(failure { bus.publish(KernelPingedIntegrationEvent()) }, "did not handle")
        bus.stop()
    }

    @Test
    fun `an Error fails the publish and the consumer keeps running`() = runBlocking {
        val runs = AtomicInteger()
        subscribe("a") { if (runs.incrementAndGet() <= 2) throw AssertionError("not an exception") }
        val bus = bus()
        bus.start()
        repeat(2) { assertFailsWith<IllegalStateException> { bus.publish(KernelPingedIntegrationEvent()) } }
        bus.publish(KernelPingedIntegrationEvent())
        bus.stop()
    }

    @Test
    fun `stopping cancels deliveries and releases publishers`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        subscribe("a") {
            started.complete(Unit)
            awaitCancellation()
        }
        val bus = bus()
        bus.start()
        coroutineScope {
            val publisher = async { failure { bus.publish(KernelPingedIntegrationEvent()) } }
            started.await()
            bus.stop()
            assertContains(publisher.await(), "stopped before delivering")
        }
        assertEquals(0, dispatcher.inFlight)
    }

    @Test
    fun `an unreachable broker keeps events in the outbox`() = runBlocking {
        subscribe("a") {}
        // Port 1 refuses connections.
        val bus = RabbitMqEventBus(RabbitMqSettings("amqp://guest:guest@127.0.0.1:1", "x"), 1, subscriptions, dispatcher)
        assertEquals("rabbitmq", bus.transportName)
        assertContains(failure { bus.publish(KernelPingedIntegrationEvent()) }, "has not started")
        bus.start()
        assertFailsWith<IllegalStateException> { bus.start() }
        delay(100.milliseconds)
        assertEquals(0, bus.pendingCount("a"))
        assertEquals(0, bus.deadLetterCount("a"))
        assertNotNull(assertFailsWith<BrokerUnavailableException> { bus.redrive("a") }.message)
        assertContains(failure { bus.publish(KernelPingedIntegrationEvent()) }, "not connected")
        withTimeout(10.seconds) { bus.stop() }
        assertContains(failure { bus.publish(KernelPingedIntegrationEvent()) }, "stopped")
    }
}
