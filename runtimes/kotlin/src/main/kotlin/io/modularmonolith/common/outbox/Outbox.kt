package io.modularmonolith.common.outbox

import io.modularmonolith.common.database.Database
import io.modularmonolith.common.database.qualified
import io.modularmonolith.common.domain.Entity
import io.modularmonolith.common.eventbus.encodeRuntimeClass
import io.modularmonolith.common.json.AppJson
import io.modularmonolith.common.telemetry.TraceContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/** Writes the domain events that aggregates raised to one module's `outbox_messages`. */
class Outbox internal constructor(schema: String, private val database: Database, private val wakeup: WakeupSignal) {
    private val insertSql = """
        INSERT INTO ${qualified(schema, "outbox_messages")} (id, type, content, trace_parent, occurred_on_utc)
        VALUES (?, ?, CAST(? AS jsonb), ?, ?)
        """

    /** Call it in the transaction that writes [entities], so the events commit with the change or not at all. */
    suspend fun saveEvents(vararg entities: Entity) {
        val events = entities.flatMap { it.takeDomainEvents() }
        if (events.isEmpty()) return
        val traceParent = TraceContext.current()?.traceParent
        database.executeBatch(insertSql, events.map {
            listOf(
                it.id,
                DomainEventHandlers.wireType(it.javaClass),
                AppJson.encodeRuntimeClass(it),
                traceParent,
                it.occurredOnUtc,
            )
        })
        database.afterCommit(wakeup::pulse)
    }
}

/**
 * Wakes the outbox workers of one module. It holds at most one pulse and one waiting worker takes it, so a commit
 * wakes one idle worker instead of all of them. A pulse sent while every worker is busy stays for the next one.
 */
class WakeupSignal {
    private val pulses = Channel<Unit>(1, BufferOverflow.DROP_OLDEST)

    fun pulse() {
        pulses.trySend(Unit)
    }

    suspend fun await() = pulses.receive()

    suspend fun awaitAtMost(timeout: Duration) {
        withTimeoutOrNull(timeout) { pulses.receive() }
    }
}
