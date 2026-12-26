package io.modularmonolith.common.eventbus

import io.modularmonolith.common.EventBusSettings
import io.modularmonolith.common.domain.DomainError
import io.modularmonolith.common.domain.Done
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.newId
import io.modularmonolith.common.rethrowIfCancelled
import io.modularmonolith.common.telemetry.Counter
import io.modularmonolith.common.telemetry.Metrics
import io.modularmonolith.common.telemetry.SpanKind
import io.modularmonolith.common.telemetry.withSpan
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

@Serializable
data class DeadLetterItem(
    val id: Uuid,
    val eventId: Uuid,
    val topicName: String,
    val subscriptionName: String,
    val errorMessage: String,
    val attempts: Int,
    val failedAtUtc: Instant,
)

/**
 * Runs one subscription's handler for one event, for either transport: retries with exponential backoff, consumer
 * spans, counters and the list of dead letters.
 */
class SubscriptionDispatcher(private val settings: EventBusSettings) {
    private data class Key(val eventId: Uuid, val subscription: String)

    private class StoredDeadLetter(
        val item: DeadLetterItem,
        val subscription: Subscription,
        val event: IntegrationEvent,
    )

    private val deadLetters = ConcurrentHashMap<Key, StoredDeadLetter>()
    private val delivering = AtomicInteger()
    private val published = AtomicLong()

    val inFlight: Int get() = delivering.get()
    val totalPublished: Long get() = published.get()

    fun recordPublished(topic: String) {
        published.incrementAndGet()
        Metrics.global.add(Counter.EVENTS_PUBLISHED, 1, "topic" to topic)
    }

    /** The dead letters of this process, newest first. */
    fun deadLetters(): List<DeadLetterItem> = deadLetters.values.map { it.item }.sortedByDescending { it.failedAtUtc }

    /** True once the handler succeeds, false after its last attempt failed and the event was dead-lettered. */
    suspend fun deliver(
        subscription: Subscription,
        event: IntegrationEvent,
        traceParent: String?,
        transport: String,
    ): Boolean {
        delivering.incrementAndGet()
        try {
            var attempt = 1
            while (true) {
                val failure = attempt(subscription, event, traceParent, transport, attempt) ?: return true
                if (attempt >= settings.maxDeliveryAttempts) {
                    log.error("Subscription {} exhausted {} attempts for event {}; dead-lettered.",
                        subscription.name, attempt, event.id, failure)
                    storeDeadLetter(subscription, event, attempt, failure)
                    subscription.deadLettered.incrementAndGet()
                    count(Counter.EVENTS_DEAD_LETTERED, subscription)
                    return false
                }
                val backoff = settings.initialRetryDelay * (1 shl (attempt - 1).coerceAtMost(MAX_BACKOFF_DOUBLINGS))
                log.warn("Subscription {} failed event {} on attempt {}/{}; retrying in {}.",
                    subscription.name, event.id, attempt, settings.maxDeliveryAttempts, backoff, failure)
                subscription.retried.incrementAndGet()
                count(Counter.EVENTS_RETRIED, subscription)
                delay(backoff)
                attempt++
            }
        } finally {
            delivering.decrementAndGet()
        }
    }

    /** Runs a dead letter's handler again. Null when no dead letter has that id. */
    suspend fun replay(deadLetterId: Uuid, transport: String): Result<Unit>? {
        val stored = deadLetters.values.find { it.item.id == deadLetterId } ?: return null
        if (deliver(stored.subscription, stored.event, null, transport)) {
            return Done
        }
        // The failed replay replaced the stored item, so that one carries the latest error.
        val latest = deadLetters[Key(stored.event.id, stored.subscription.name)] ?: stored
        return DomainError.Conflict("EventBus.ReplayFailed", "The handler failed again: ${latest.item.errorMessage}")
    }

    /** Runs the handler once and returns what it threw, or null when it succeeded. */
    private suspend fun attempt(
        subscription: Subscription,
        event: IntegrationEvent,
        traceParent: String?,
        transport: String,
        number: Int,
    ): Exception? = withSpan(
        "process ${subscription.name}",
        SpanKind.CONSUMER,
        traceParent,
        mapOf(
            "messaging.system" to transport,
            "messaging.destination.name" to subscription.topic,
            "messaging.consumer.group.name" to subscription.name,
            "messaging.message.id" to event.id.toString(),
            "messaging.delivery.attempt" to number.toString(),
        ),
    ) { span ->
        try {
            subscription.handle(event)
            deadLetters.remove(Key(event.id, subscription.name))
            subscription.delivered.incrementAndGet()
            count(Counter.EVENTS_DELIVERED, subscription)
            null
        } catch (e: Exception) {
            e.rethrowIfCancelled()
            span.recordError(e)
            e
        }
    }

    private fun storeDeadLetter(subscription: Subscription, event: IntegrationEvent, attempts: Int, failure: Exception) {
        deadLetters.compute(Key(event.id, subscription.name)) { _, existing ->
            val item = DeadLetterItem(
                // An event that fails again keeps its id, so the id stays valid for another replay.
                id = existing?.item?.id ?: newId(),
                eventId = event.id,
                topicName = subscription.topic,
                subscriptionName = subscription.name,
                errorMessage = failure.message ?: failure.javaClass.simpleName,
                attempts = attempts,
                failedAtUtc = Clock.System.now(),
            )
            StoredDeadLetter(item, subscription, event)
        }
    }

    private fun count(counter: Counter, subscription: Subscription) =
        Metrics.global.add(counter, 1, "topic" to subscription.topic, "subscription" to subscription.name)

    private companion object {
        const val MAX_BACKOFF_DOUBLINGS = 20
        val log = LoggerFactory.getLogger(SubscriptionDispatcher::class.java)
    }
}
