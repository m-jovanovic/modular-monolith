package io.modularmonolith.modules.orders.domain

import io.modularmonolith.common.domain.DomainEvent
import kotlinx.serialization.Serializable
import kotlin.time.Instant
import kotlin.uuid.Uuid

@Serializable
data class OrderPlacedDomainEvent(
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
    val items: List<OrderLine>,
) : DomainEvent

/** The customer asked to cancel. Shipments decides whether the order is cancelled. */
@Serializable
data class OrderCancelledDomainEvent(
    override val id: Uuid,
    override val occurredOnUtc: Instant,
    val orderId: Uuid,
    val orderNumber: String,
    val reason: String,
) : DomainEvent
