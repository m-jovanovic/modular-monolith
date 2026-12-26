package io.modularmonolith.modules.shipments.domain

import io.modularmonolith.common.domain.DomainEvent
import kotlinx.serialization.Serializable
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Raised once, when the shipment first leaves `Pending`; from then on its order cannot be cancelled. */
@Serializable
data class ShipmentFulfilmentStartedDomainEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val shipmentId: Uuid,
    val shipmentNumber: String,
    val orderId: Uuid,
) : DomainEvent

@Serializable
data class ShipmentDispatchedDomainEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val shipmentId: Uuid,
    val shipmentNumber: String,
    val orderId: Uuid,
    val carrier: String,
    val trackingCode: String,
) : DomainEvent

@Serializable
data class ShipmentDeliveredDomainEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val shipmentId: Uuid,
    val shipmentNumber: String,
    val orderId: Uuid,
    val deliveredAtUtc: Instant,
) : DomainEvent

@Serializable
data class OrderCancellationAcceptedDomainEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val orderId: Uuid,
    val orderNumber: String,
) : DomainEvent
