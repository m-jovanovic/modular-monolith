package io.modularmonolith.common.inbox

import io.modularmonolith.common.database.Database
import io.modularmonolith.common.database.qualified
import io.modularmonolith.common.eventbus.IntegrationEvent
import io.modularmonolith.common.eventbus.IntegrationEventHandler
import io.modularmonolith.common.eventbus.Subscription
import io.modularmonolith.common.eventbus.Subscriptions
import io.modularmonolith.common.eventbus.toJson
import io.modularmonolith.common.eventbus.topic
import io.modularmonolith.common.eventbus.topicOf
import io.modularmonolith.common.telemetry.SpanKind
import io.modularmonolith.common.telemetry.withSpan
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import kotlin.reflect.KClass

/**
 * Runs each event at most once per subscription of one module. A delivery first claims (event id, subscription) with
 * `INSERT ... ON CONFLICT DO NOTHING` in the handler's own transaction: a duplicate inserts nothing and is skipped, a
 * concurrent one waits on the same key, and a handler that fails rolls its claim back so the next delivery runs it.
 */
class Inbox(schema: String, private val database: Database, private val subscriptions: Subscriptions) {
    private val claimSql = """
        WITH claim AS (
            INSERT INTO ${qualified(schema, "inbox_message_consumers")} (inbox_message_id, name) VALUES (?, ?)
            ON CONFLICT DO NOTHING RETURNING inbox_message_id
        ), record AS (
            INSERT INTO ${qualified(schema, "inbox_messages")} (id, type, content, occurred_on_utc, processed_on_utc)
            SELECT inbox_message_id, CAST(? AS text), CAST(? AS jsonb), CAST(? AS timestamptz), now() FROM claim
            ON CONFLICT (id) DO NOTHING
        )
        SELECT EXISTS (SELECT 1 FROM claim)
        """

    /** Subscribes [handler] as [name] (`<module>.<topic>`) to the topic of [E]. */
    inline fun <reified E : IntegrationEvent> subscribe(name: String, handler: IntegrationEventHandler<E>) =
        subscribe(name, E::class, serializer<E>(), handler)

    fun <E : IntegrationEvent> subscribe(
        name: String, type: KClass<E>, serializer: KSerializer<E>, handler: IntegrationEventHandler<E>,
    ) {
        val typeName = type.java.simpleName
        subscriptions.add(
            Subscription(name, topicOf(typeName), typeName, handler.javaClass.simpleName, serializer) { event ->
                consume(name, type.java.cast(event), handler)
            },
        )
    }

    /** Runs [handler] unless [subscription] already consumed the event. True when it ran. */
    suspend fun <E : IntegrationEvent> consume(
        subscription: String, event: E, handler: IntegrationEventHandler<E>,
    ): Boolean = withSpan(
        "inbox.consume $subscription",
        SpanKind.INTERNAL,
        attributes = mapOf("messaging.inbox.consumer" to subscription, "messaging.message.id" to event.id.toString()),
    ) {
        database.transaction {
            database.isTrue(claimSql, event.id, subscription, event.topic, event.toJson(), event.occurredOnUtc)
                .also { isNew -> if (isNew) handler.handle(event) }
        }
    }
}
