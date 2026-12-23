package io.modularmonolith.modules.inventory.contracts

import io.modularmonolith.common.eventbus.IntegrationEvent
import kotlinx.serialization.Serializable
import kotlin.time.Instant
import kotlin.uuid.Uuid

@Serializable
data class LowStockDetectedIntegrationEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val productId: Uuid,
    val sku: String,
    val productName: String,
    val availableQuantity: Int,
    val reorderThreshold: Int,
) : IntegrationEvent

/** All items of the order are reserved. It carries the address, so Shipments does not need to ask Orders. */
@Serializable
data class OrderStockReservedIntegrationEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val orderId: Uuid,
    val customerId: Uuid,
    val orderNumber: String,
    val recipientName: String,
    val shippingStreet: String,
    val shippingCity: String,
    val shippingCountry: String,
    val shippingPostalCode: String,
    val reservedItems: List<ReservedOrderLineContract>,
) : IntegrationEvent

@Serializable
data class ReservedOrderLineContract(
    val productId: Uuid,
    val sku: String,
    val productName: String,
    val quantity: Int,
)

@Serializable
data class OrderStockRejectedIntegrationEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val orderId: Uuid,
    val orderNumber: String,
    val reason: String,
) : IntegrationEvent
