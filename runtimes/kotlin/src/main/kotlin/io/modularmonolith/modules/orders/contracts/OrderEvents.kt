package io.modularmonolith.modules.orders.contracts

import io.modularmonolith.common.domain.Money
import io.modularmonolith.common.eventbus.IntegrationEvent
import kotlinx.serialization.Serializable
import kotlin.time.Instant
import kotlin.uuid.Uuid

@Serializable
data class OrderPlacedIntegrationEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val orderId: Uuid,
    val orderNumber: String,
    val customerId: Uuid,
    val customerName: String,
    val recipientName: String = customerName,
    val customerEmail: String,
    val shippingStreet: String,
    val shippingCity: String,
    val shippingCountry: String,
    val shippingPostalCode: String,
    val items: List<OrderLineItemContract>,
) : IntegrationEvent

@Serializable
data class OrderLineItemContract(
    val productId: Uuid,
    val sku: String,
    val productName: String,
    val quantity: Int,
    val unitPrice: Money,
)

@Serializable
data class OrderCancelledIntegrationEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val orderId: Uuid,
    val orderNumber: String,
    val reason: String,
) : IntegrationEvent
