package io.modularmonolith.modules.shipments.contracts

import io.modularmonolith.common.eventbus.IntegrationEvent
import kotlinx.serialization.Serializable
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Shipments accepted the cancellation of an order: no shipment for it was or will be picked, so the order is cancelled
 * and its reserved stock can be released.
 */
@Serializable
data class OrderCancellationAcceptedIntegrationEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val orderId: Uuid,
    val orderNumber: String,
) : IntegrationEvent

/** The warehouse started work on the shipment, so its order can no longer be cancelled. */
@Serializable
data class ShipmentFulfilmentStartedIntegrationEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val shipmentId: Uuid,
    val shipmentNumber: String,
    val orderId: Uuid,
) : IntegrationEvent

@Serializable
data class ShipmentDispatchedIntegrationEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val shipmentId: Uuid,
    val shipmentNumber: String,
    val orderId: Uuid,
    val carrier: String,
    val trackingCode: String,
) : IntegrationEvent

@Serializable
data class ShipmentDeliveredIntegrationEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val shipmentId: Uuid,
    val shipmentNumber: String,
    val orderId: Uuid,
    val deliveredAtUtc: Instant,
) : IntegrationEvent
