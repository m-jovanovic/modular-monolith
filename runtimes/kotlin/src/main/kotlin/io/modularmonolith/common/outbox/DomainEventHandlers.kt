package io.modularmonolith.common.outbox

import io.modularmonolith.common.domain.DomainEvent
import io.modularmonolith.common.json.AppJson
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.serializer
import kotlin.reflect.KClass
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Handles a domain event after its transaction committed, usually by publishing an integration event. It may run again
 * after a failure. Its class name is recorded per message, so write a named class for each handler.
 */
fun interface DomainEventHandler<in E : DomainEvent> {
    suspend fun handle(event: E)
}

/** The domain events one module's outbox dispatches, by the wire type the rows carry, and who handles them. */
class DomainEventHandlers {
    internal class Handler(val name: String, val handle: suspend (DomainEvent) -> Unit)

    internal class EventType(private val serializer: KSerializer<out DomainEvent>) {
        val handlers = mutableListOf<Handler>()

        /** An event written without its own id or time takes those of its row. */
        fun read(content: String, id: Uuid, occurredOnUtc: Instant): DomainEvent {
            val payload = AppJson.parseToJsonElement(content).jsonObject
            val envelope = mapOf("id" to id.toString(), "occurredOnUtc" to occurredOnUtc.toString())
                .filterKeys { payload[it] == null || payload[it] is JsonNull }
                .mapValues { JsonPrimitive(it.value) }
            return AppJson.decodeFromJsonElement(serializer, JsonObject(payload + envelope))
        }
    }

    private val types = mutableMapOf<String, EventType>()

    /** Runs [handler] for every [E] this module raises. */
    inline fun <reified E : DomainEvent> on(handler: DomainEventHandler<E>) = on(E::class, serializer<E>(), handler)

    fun <E : DomainEvent> on(type: KClass<E>, serializer: KSerializer<E>, handler: DomainEventHandler<E>) {
        types.getOrPut(wireType(type.java)) { EventType(serializer) }.handlers +=
            Handler(handler.javaClass.name) { handler.handle(type.java.cast(it)) }
    }

    internal fun typeOf(wireType: String): EventType =
        checkNotNull(types[wireType]) { "Unsupported outbox event type '$wireType'." }

    internal companion object {
        /** The only names the outbox reads: `ProductPublishedDomainEvent.v1`. */
        fun wireType(type: Class<*>): String = "${type.simpleName}.v1"
    }
}
