package io.modularmonolith.common.domain

import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Something that happened to an aggregate. It reaches its handlers through the module's outbox. */
interface DomainEvent {
    val id: Uuid
    val occurredOnUtc: Instant
}

/** A time-ordered UUIDv7, so new rows land at the end of the primary-key index instead of scattering across it. */
fun newId(): Uuid = Uuid.generateV7()
