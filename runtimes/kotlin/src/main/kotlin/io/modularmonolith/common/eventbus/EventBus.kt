package io.modularmonolith.common.eventbus

import io.modularmonolith.common.json.AppJson
import io.modularmonolith.common.json.encodeRuntimeClass
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** A fact one module tells the others, declared in the producer's `contracts`. */
interface IntegrationEvent {
    val id: Uuid
    val occurredOnUtc: Instant
}

/** The event as camelCase JSON, written with the serializer of its own class. */
internal fun IntegrationEvent.toJson(): String = AppJson.encodeRuntimeClass(this)

/** Handles one integration event for one subscription, inside the subscriber's inbox transaction. */
fun interface IntegrationEventHandler<in E : IntegrationEvent> {
    suspend fun handle(event: E)
}

/**
 * Publishes integration events to the subscribers of their topic. `EventBus__Transport` picks one of two transports:
 * [InMemoryEventBus] (bounded channels, the default) or [RabbitMqEventBus].
 */
interface EventBus {
    /** The name that diagnostics and telemetry report. */
    val transportName: String

    /** Freezes the subscriptions and starts consuming. */
    fun start()

    /**
     * Returns once every subscriber has the event: handled (in memory) or confirmed by the broker (RabbitMQ). Throws
     * when it could not be delivered, so the outbox message stays pending.
     */
    suspend fun publish(event: IntegrationEvent)

    /** Messages of one subscription that its handler has not picked up yet. */
    suspend fun pendingCount(subscription: String): Int

    /** Messages in the subscription's dead-letter queue at the broker. */
    suspend fun deadLetterCount(subscription: String): Int

    /**
     * Moves the messages in the subscription's dead-letter queue at the broker back to its queue and returns how many.
     * Throws [BrokerUnavailableException] when the broker is unreachable or fails midway.
     */
    suspend fun redrive(subscription: String): Int

    suspend fun stop()
}

class BrokerUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
