package io.modularmonolith.modules.users.domain

import io.modularmonolith.common.domain.DomainEvent
import kotlinx.serialization.Serializable
import kotlin.time.Instant
import kotlin.uuid.Uuid

@Serializable
data class UserRegisteredDomainEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val userId: Uuid,
) : DomainEvent

@Serializable
data class UserProfileUpdatedDomainEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val userId: Uuid,
    val email: String,
    val firstName: String,
    val lastName: String,
) : DomainEvent
