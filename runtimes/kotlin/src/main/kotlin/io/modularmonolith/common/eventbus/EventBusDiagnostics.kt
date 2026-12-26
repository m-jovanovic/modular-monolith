package io.modularmonolith.common.eventbus

import io.modularmonolith.common.domain.Result
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

@Serializable
data class SubscriptionSnapshot(
    val topicName: String,
    val eventTypeName: String,
    val subscriptionName: String,
    val handlerTypeName: String,
    val pendingMessages: Int,
    val deliveredCount: Long,
    val retriedCount: Long,
    val deadLetteredCount: Long,
    val deadLetterQueueMessages: Int,
)

/** Safe to show anonymously: counters and subscriptions, no error text and no dead letters. */
@Serializable
data class EventBusSnapshot(
    val transport: String,
    val totalPublished: Long,
    val totalDelivered: Long,
    val totalRetried: Long,
    val totalDeadLettered: Long,
    val activeInFlight: Int,
    val subscriptions: List<SubscriptionSnapshot>,
)

/** What the system endpoints show and do with the bus, whichever transport it runs on. */
class EventBusDiagnostics(
    private val bus: EventBus,
    private val subscriptions: Subscriptions,
    private val dispatcher: SubscriptionDispatcher,
) {
    val transportName: String get() = bus.transportName

    suspend fun snapshot(): EventBusSnapshot {
        val rows = subscriptions.all.sortedWith(compareBy({ it.topic }, { it.name })).map {
            SubscriptionSnapshot(
                topicName = it.topic,
                eventTypeName = it.eventTypeName,
                subscriptionName = it.name,
                handlerTypeName = it.handlerTypeName,
                pendingMessages = bus.pendingCount(it.name),
                deliveredCount = it.delivered.get(),
                retriedCount = it.retried.get(),
                deadLetteredCount = it.deadLettered.get(),
                deadLetterQueueMessages = bus.deadLetterCount(it.name),
            )
        }
        return EventBusSnapshot(
            transport = bus.transportName,
            totalPublished = dispatcher.totalPublished,
            totalDelivered = rows.sumOf { it.deliveredCount },
            totalRetried = rows.sumOf { it.retriedCount },
            totalDeadLettered = rows.sumOf { it.deadLetteredCount },
            activeInFlight = dispatcher.inFlight,
            subscriptions = rows,
        )
    }

    fun deadLetters(): List<DeadLetterItem> = dispatcher.deadLetters()

    /** Null when no dead letter of this process has that id. */
    suspend fun replay(deadLetterId: Uuid): Result<Unit>? = dispatcher.replay(deadLetterId, bus.transportName)

    /** Moves a subscription's dead letters at the broker back to its queue. Null when there is no such subscription. */
    suspend fun redrive(subscription: String): Int? =
        subscriptions.byName(subscription)?.let { bus.redrive(it.name) }

    suspend fun isIdle(): Boolean = dispatcher.inFlight == 0 && subscriptions.all.all { bus.pendingCount(it.name) == 0 }
}
