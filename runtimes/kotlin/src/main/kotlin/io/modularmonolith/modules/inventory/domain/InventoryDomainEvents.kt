package io.modularmonolith.modules.inventory.domain

import io.modularmonolith.common.domain.DomainEvent
import kotlinx.serialization.Serializable
import kotlin.time.Instant
import kotlin.uuid.Uuid

@Serializable
data class LowStockDetectedDomainEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val productId: Uuid,
    val sku: String,
    val productName: String,
    val availableQuantity: Int,
    val reorderThreshold: Int,
) : DomainEvent

@Serializable
data class ReservedLineSnapshot(
    val productId: Uuid,
    val sku: String,
    val productName: String,
    val quantity: Int,
)

@Serializable
data class OrderStockReservedDomainEvent(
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
    val reservedItems: List<ReservedLineSnapshot>,
) : DomainEvent

@Serializable
data class OrderStockRejectedDomainEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val orderId: Uuid,
    val orderNumber: String,
    val reason: String,
) : DomainEvent
