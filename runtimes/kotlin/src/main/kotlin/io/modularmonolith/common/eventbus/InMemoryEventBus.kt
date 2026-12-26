package io.modularmonolith.common.eventbus

import io.modularmonolith.common.EventBusSettings
import io.modularmonolith.common.telemetry.SpanKind
import io.modularmonolith.common.telemetry.withSpan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * In-process transport: one bounded [Channel] per subscription, so a slow subscriber never delays another, each read
 * by `EventBus__ConsumerConcurrency` coroutines. A delivery that is dead-lettered, or not handled within
 * [deliveryTimeout], fails the publish and the outbox message stays pending for a later retry.
 */
class InMemoryEventBus(
    private val subscriptions: Subscriptions,
    private val dispatcher: SubscriptionDispatcher,
    private val settings: EventBusSettings,
    /** Far longer than any handler takes; it only stops an outbox worker from waiting forever on a stuck delivery. */
    private val deliveryTimeout: Duration = 2.minutes,
) : EventBus {
    private class Envelope(
        val event: IntegrationEvent,
        val traceParent: String,
        val handled: CompletableDeferred<Boolean>,
    )

    private inner class Queue(val subscription: Subscription) {
        val channel = Channel<Envelope>(settings.channelCapacity)
        val pending = AtomicInteger()
    }

    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.Default)

    @Volatile
    private var queues: Map<String, Queue>? = null

    override val transportName = "in-memory"

    override fun start() {
        check(queues == null) { "The event bus has already started." }
        val created = subscriptions.freeze().associate { it.name to Queue(it) }
        queues = created
        for (queue in created.values) {
            repeat(settings.consumerConcurrency) { scope.launch { consume(queue) } }
        }
        log.info("In-memory event bus started with {} subscriptions and {} consumers each.",
            created.size, settings.consumerConcurrency)
    }

    private suspend fun consume(queue: Queue) {
        for (envelope in queue.channel) {
            queue.pending.decrementAndGet()
            val succeeded = try {
                dispatcher.deliver(queue.subscription, envelope.event, envelope.traceParent, transportName)
            } catch (e: CancellationException) {
                // The consumer and the publisher's deferred are siblings. Either can be cancelled first.
                envelope.handled.cancel(e)
                throw e
            } catch (e: Throwable) {
                // An Error from a handler must neither end this consumer nor leave the publisher waiting.
                log.error("Subscription {} failed event {} unexpectedly.", queue.subscription.name, envelope.event.id, e)
                false
            }
            envelope.handled.complete(succeeded)
        }
    }

    override suspend fun publish(event: IntegrationEvent) {
        val started = checkNotNull(queues) { "The event bus has not started." }
        check(job.isActive) { "The event bus is stopped." }
        val topic = event.topic
        val targets = subscriptions.forTopic(topic)
        dispatcher.recordPublished(topic)
        val attributes = mapOf(
            "messaging.system" to transportName,
            "messaging.destination.name" to topic,
            "messaging.message.id" to event.id.toString(),
            "messaging.destination.subscription.count" to targets.size.toString(),
        )
        withSpan("publish $topic", SpanKind.PRODUCER, attributes = attributes) { span ->
            // As children of the bus's job these are cancelled when it stops, so a publisher never waits for a
            // consumer that is gone.
            val deliveries = targets.map { CompletableDeferred<Boolean>(job) }
            try {
                val outcomes = withTimeoutOrNull(deliveryTimeout) {
                    targets.forEachIndexed { i, target ->
                        val queue = started.getValue(target.name)
                        queue.pending.incrementAndGet()
                        try {
                            queue.channel.send(Envelope(event, span.context.traceParent, deliveries[i]))
                        } catch (e: Exception) {
                            queue.pending.decrementAndGet()
                            throw e
                        }
                    }
                    deliveries.awaitAll()
                }
                checkNotNull(outcomes) { "A subscriber of '$topic' did not handle event ${event.id} within $deliveryTimeout." }
                check(outcomes.all { it }) { "A subscriber of '$topic' dead-lettered event ${event.id}." }
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                throw IllegalStateException("The event bus stopped before delivering event ${event.id}.", e)
            } finally {
                deliveries.forEach { it.cancel() }
            }
        }
    }

    override suspend fun pendingCount(subscription: String): Int = queues?.get(subscription)?.pending?.get() ?: 0

    /** Zero: a failed event stays in the publisher's outbox. */
    override suspend fun deadLetterCount(subscription: String): Int = 0

    /** Has nothing to move, see [deadLetterCount]. */
    override suspend fun redrive(subscription: String): Int = 0

    /** A delivery in progress is cancelled; its message is still in the outbox and is delivered after a restart. */
    override suspend fun stop() {
        job.cancelAndJoin()
        queues?.values?.forEach { it.channel.cancel() }
    }

    private companion object {
        val log = LoggerFactory.getLogger(InMemoryEventBus::class.java)
    }
}
