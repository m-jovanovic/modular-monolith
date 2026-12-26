package io.modularmonolith.modules.users.contracts

import io.modularmonolith.common.eventbus.IntegrationEvent
import kotlinx.serialization.Serializable
import kotlin.time.Instant
import kotlin.uuid.Uuid

@Serializable
data class UserRegisteredIntegrationEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val userId: Uuid,
    val email: String,
    val firstName: String,
    val lastName: String,
) : IntegrationEvent

@Serializable
data class UserProfileUpdatedIntegrationEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val userId: Uuid,
    val email: String,
    val firstName: String,
    val lastName: String,
) : IntegrationEvent
