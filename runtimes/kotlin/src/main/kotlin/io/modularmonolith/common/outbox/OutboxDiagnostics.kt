package io.modularmonolith.common.outbox

import kotlin.uuid.Uuid

/** The failed messages of every module's outbox, for the system endpoints. */
class OutboxDiagnostics(private val processors: List<OutboxProcessor>) {
    /** Parked first, then newest first; ids compare as text, which is PostgreSQL's order for uuid. */
    suspend fun failedMessages(): List<FailedOutboxMessage> = processors.flatMap { it.failedMessages(MAX_LISTED) }
        .sortedWith(compareBy<FailedOutboxMessage>({ it.isParked }, { it.occurredOnUtc }, { it.id.toString() }).reversed())
        .take(MAX_LISTED)

    /** False when the module is unknown or the message is not a failed, unprocessed one. */
    suspend fun retry(module: String, messageId: Uuid): Boolean =
        processors.find { it.moduleName.equals(module, ignoreCase = true) }?.retry(messageId) ?: false

    private companion object {
        const val MAX_LISTED = 100
    }
}
