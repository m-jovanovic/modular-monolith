package io.modularmonolith.common.eventbus

import kotlinx.serialization.KSerializer
import java.util.concurrent.atomic.AtomicLong

/** One named subscriber of one topic, with its delivery counters. */
class Subscription internal constructor(
    val name: String,
    val topic: String,
    val eventTypeName: String,
    val handlerTypeName: String,
    /** Reads the event from a broker message. */
    val serializer: KSerializer<out IntegrationEvent>,
    internal val handle: suspend (IntegrationEvent) -> Unit,
) {
    internal val delivered = AtomicLong()
    internal val retried = AtomicLong()
    internal val deadLettered = AtomicLong()
}

/** Every subscription, registered by the modules at startup and frozen when the bus starts. */
class Subscriptions {
    private val registered = mutableListOf<Subscription>()
    private var frozen = false

    /** After [freeze] these never change, so a publish finds its subscribers with one lookup. */
    private var byTopic: Map<String, List<Subscription>> = emptyMap()

    val all: List<Subscription> get() = registered

    fun add(subscription: Subscription) {
        check(!frozen) { "Cannot subscribe '${subscription.name}' after the event bus has started." }
        check(byName(subscription.name) == null) { "Subscription '${subscription.name}' is registered twice." }
        registered += subscription
    }

    fun freeze(): List<Subscription> {
        frozen = true
        byTopic = registered.groupBy { it.topic }
        return registered
    }

    fun forTopic(topic: String): List<Subscription> = byTopic[topic].orEmpty()

    fun byName(name: String): Subscription? = registered.find { it.name == name }
}

/** `OrderPlacedIntegrationEvent` is published on the topic `order-placed`. */
fun topicOf(eventTypeName: String): String = eventTypeName.removeSuffix("IntegrationEvent")
    .replace(Regex("(?<!^)[A-Z]")) { "-${it.value}" }
    .lowercase()

private val topics = object : ClassValue<String>() {
    override fun computeValue(type: Class<*>) = topicOf(type.simpleName)
}

val IntegrationEvent.topic: String get() = topics.get(javaClass)
