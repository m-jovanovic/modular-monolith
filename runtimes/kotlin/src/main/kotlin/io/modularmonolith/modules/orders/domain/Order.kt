package io.modularmonolith.modules.orders.domain

import io.modularmonolith.common.domain.Done
import io.modularmonolith.common.domain.Entity
import io.modularmonolith.common.domain.Money
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.documentNumber
import io.modularmonolith.common.domain.newId
import kotlin.time.Instant
import kotlin.uuid.Uuid

enum class OrderStatus {
    PendingStock, Confirmed, Shipped, Delivered, StockRejected,

    /** The customer asked to cancel, and Shipments has not yet confirmed that the warehouse had not started. */
    CancellationPending,
    Cancelled,
}

data class ShippingAddress(val street: String, val city: String, val country: String, val postalCode: String) {
    fun trimmed() = ShippingAddress(street.trim(), city.trim(), country.trim(), postalCode.trim())
}

/**
 * An order from placement to delivery. The other modules report progress through events that can arrive in any order,
 * so the functions for them return whether the event still applied instead of failing.
 */
class Order(
    val id: Uuid,
    val orderNumber: String,
    val customerId: Uuid,
    val customerName: String,
    val customerEmail: String,
    val address: ShippingAddress,
    val currency: String,
    val totalAmount: Money,
    status: OrderStatus,
    carrier: String?,
    trackingCode: String?,
    rejectionReason: String?,
    cancellationReason: String?,
    val idempotencyKey: String?,
    fulfilmentStartedAtUtc: Instant?,
    val createdAtUtc: Instant,
    updatedAtUtc: Instant,
) : Entity() {
    var status: OrderStatus = status
        private set
    var carrier: String? = carrier
        private set
    var trackingCode: String? = trackingCode
        private set
    var rejectionReason: String? = rejectionReason
        private set
    var cancellationReason: String? = cancellationReason
        private set

    /** When Orders heard that the warehouse started on the order; from then on it cannot be cancelled. */
    var fulfilmentStartedAtUtc: Instant? = fulfilmentStartedAtUtc
        private set
    var updatedAtUtc: Instant = updatedAtUtc
        private set

    fun confirmStock(now: Instant): Boolean {
        if (status != OrderStatus.PendingStock) return false
        moveTo(OrderStatus.Confirmed, now)
        return true
    }

    fun rejectStock(reason: String, now: Instant): Boolean {
        if (status != OrderStatus.PendingStock) return false
        rejectionReason = reason
        moveTo(OrderStatus.StockRejected, now)
        return true
    }

    /**
     * Asks for a cancellation; [confirmCancellation] completes it once Shipments accepts. This module hears about
     * picking with a delay, so only Shipments knows for certain that the warehouse has not started.
     */
    fun cancel(reason: String, now: Instant): Result<Unit> {
        when (status) {
            OrderStatus.CancellationPending -> return Done
            OrderStatus.PendingStock, OrderStatus.Confirmed -> Unit
            else -> return OrderErrors.cannotCancel(status)
        }
        if (fulfilmentStartedAtUtc != null) return OrderErrors.fulfilmentStarted
        val givenReason = reason.trim().ifEmpty { "Customer requested cancellation" }
        cancellationReason = givenReason
        moveTo(OrderStatus.CancellationPending, now)
        raise(OrderCancelledDomainEvent(newId(), now, id, orderNumber, givenReason))
        return Done
    }

    fun confirmCancellation(now: Instant): Boolean {
        if (status != OrderStatus.CancellationPending) return false
        moveTo(OrderStatus.Cancelled, now)
        return true
    }

    /**
     * Picking can start before this module has handled the stock reservation, so `PendingStock` counts too. A pending
     * cancellation lost the race: Shipments refused it, and the order goes on.
     */
    fun markFulfilmentStarted(now: Instant): Boolean {
        if (fulfilmentStartedAtUtc != null) return false
        when (status) {
            OrderStatus.PendingStock, OrderStatus.Confirmed -> moveTo(status, now)
            OrderStatus.CancellationPending -> {
                cancellationReason = null
                moveTo(OrderStatus.Confirmed, now)
            }
            else -> return false
        }
        fulfilmentStartedAtUtc = now
        return true
    }

    /** An order whose delivery was handled first stays `Delivered` and only takes the carrier it never got. */
    fun markShipped(carrier: String, trackingCode: String, now: Instant): Boolean {
        val next = when (status) {
            OrderStatus.PendingStock, OrderStatus.Confirmed, OrderStatus.CancellationPending -> OrderStatus.Shipped
            OrderStatus.Delivered -> if (this.carrier == null) OrderStatus.Delivered else return false
            OrderStatus.Shipped, OrderStatus.StockRejected, OrderStatus.Cancelled -> return false
        }
        this.carrier = carrier
        this.trackingCode = trackingCode
        cancellationReason = null
        moveTo(next, now)
        return true
    }

    /** A delivered shipment implies reserved stock and a dispatch, whose events may still be on their way. */
    fun markDelivered(now: Instant): Boolean {
        when (status) {
            OrderStatus.PendingStock, OrderStatus.Confirmed, OrderStatus.CancellationPending, OrderStatus.Shipped -> Unit
            OrderStatus.Delivered, OrderStatus.StockRejected, OrderStatus.Cancelled -> return false
        }
        cancellationReason = null
        moveTo(OrderStatus.Delivered, now)
        return true
    }

    private fun moveTo(next: OrderStatus, now: Instant) {
        status = next
        updatedAtUtc = now
    }

    /** A new order with its items. Items never change, so an [Order] that is loaded for a change comes without them. */
    class Placed(val order: Order, val items: List<OrderItem>)

    companion object {
        /** [recipientName] receives the shipment; a blank one means the customer. */
        fun place(
            customer: Customer,
            recipientName: String,
            address: ShippingAddress,
            currency: String,
            lines: List<OrderLine>,
            idempotencyKey: String?,
            now: Instant,
        ): Result<Placed> {
            if (lines.isEmpty()) return OrderErrors.emptyOrder
            val items = lines.map { OrderItem(newId(), it) }
            val total = items.fold(Money.ZERO) { sum, item -> sum + item.lineTotal }
            if (!total.fitsColumn) return OrderErrors.amountTooLarge

            val id = newId()
            val order = Order(
                id = id,
                orderNumber = documentNumber("ORD", id, now),
                customerId = customer.id,
                customerName = customer.fullName,
                customerEmail = customer.email,
                address = address.trimmed(),
                currency = currency.trim().uppercase(),
                totalAmount = total,
                status = OrderStatus.PendingStock,
                carrier = null,
                trackingCode = null,
                rejectionReason = null,
                cancellationReason = null,
                idempotencyKey = idempotencyKey,
                fulfilmentStartedAtUtc = null,
                createdAtUtc = now,
                updatedAtUtc = now,
            )
            order.raise(order.placedEvent(recipientName.trim().ifEmpty { order.customerName }, lines))
            return Ok(Placed(order, items))
        }
    }

    private fun placedEvent(recipientName: String, lines: List<OrderLine>) = OrderPlacedDomainEvent(
        id = newId(),
        occurredOnUtc = createdAtUtc,
        orderId = id,
        orderNumber = orderNumber,
        customerId = customerId,
        customerName = customerName,
        recipientName = recipientName,
        customerEmail = customerEmail,
        shippingStreet = address.street,
        shippingCity = address.city,
        shippingCountry = address.country,
        shippingPostalCode = address.postalCode,
        items = lines,
    )
}
