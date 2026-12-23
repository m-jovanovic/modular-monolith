package io.modularmonolith.modules.shipments.domain

import io.modularmonolith.common.domain.Done
import io.modularmonolith.common.domain.Entity
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.documentNumber
import io.modularmonolith.common.domain.newId
import io.modularmonolith.common.domain.randomTail
import kotlin.time.Instant
import kotlin.uuid.Uuid

enum class ShipmentStatus { Pending, Picking, Packed, Dispatched, Delivered, Cancelled }

/** Where the goods go, exactly as the order says. */
data class Destination(
    val recipientName: String,
    val street: String,
    val city: String,
    val country: String,
    val postalCode: String,
)

class ShipmentItem(val id: Uuid, val productId: Uuid, val sku: String, val productName: String, val quantity: Int)

/** The goods of one order. The warehouse may skip steps, but never goes back. */
class Shipment(
    val id: Uuid,
    val shipmentNumber: String,
    val orderId: Uuid,
    /** Null for a shipment from before the purchaser was recorded; only staff can see it. */
    val customerId: Uuid?,
    val orderNumber: String,
    val destination: Destination,
    status: ShipmentStatus,
    carrier: String?,
    trackingCode: String?,
    val createdAtUtc: Instant,
    updatedAtUtc: Instant,
    dispatchedAtUtc: Instant?,
    deliveredAtUtc: Instant?,
) : Entity() {
    var status: ShipmentStatus = status
        private set
    var carrier: String? = carrier
        private set
    var trackingCode: String? = trackingCode
        private set
    var updatedAtUtc: Instant = updatedAtUtc
        private set
    var dispatchedAtUtc: Instant? = dispatchedAtUtc
        private set
    var deliveredAtUtc: Instant? = deliveredAtUtc
        private set

    fun startPicking(now: Instant): Result<Unit> {
        if (status != ShipmentStatus.Pending) return ShipmentErrors.invalidTransition(status, "start-picking")
        fulfilTo(ShipmentStatus.Picking, now)
        return Done
    }

    fun pack(now: Instant): Result<Unit> {
        if (status != ShipmentStatus.Pending && status != ShipmentStatus.Picking) {
            return ShipmentErrors.invalidTransition(status, "mark-packed")
        }
        fulfilTo(ShipmentStatus.Packed, now)
        return Done
    }

    /** A blank [trackingCode] gets one made from the shipment's id. */
    fun dispatch(carrier: String, trackingCode: String, now: Instant): Result<Unit> {
        when (status) {
            ShipmentStatus.Pending, ShipmentStatus.Picking, ShipmentStatus.Packed -> Unit
            else -> return ShipmentErrors.invalidTransition(status, "dispatch")
        }
        val usedCarrier = carrier.trim()
        val usedCode = normalizeTrackingCode(trackingCode).ifEmpty { "TRK-${id.randomTail()}" }
        fulfilTo(ShipmentStatus.Dispatched, now)
        this.carrier = usedCarrier
        this.trackingCode = usedCode
        dispatchedAtUtc = now
        raise(ShipmentDispatchedDomainEvent(newId(), now, id, shipmentNumber, orderId, usedCarrier, usedCode))
        return Done
    }

    fun confirmDelivery(now: Instant): Result<Unit> {
        if (status != ShipmentStatus.Dispatched) return ShipmentErrors.invalidTransition(status, "confirm-delivery")
        moveTo(ShipmentStatus.Delivered, now)
        deliveredAtUtc = now
        raise(ShipmentDeliveredDomainEvent(newId(), now, id, shipmentNumber, orderId, now))
        return Done
    }

    /** False once the warehouse has started: the goods are committed. */
    internal fun cancelBeforeFulfilment(now: Instant): Boolean {
        if (status != ShipmentStatus.Pending) return status == ShipmentStatus.Cancelled
        moveTo(ShipmentStatus.Cancelled, now)
        return true
    }

    private fun fulfilTo(next: ShipmentStatus, now: Instant) {
        if (status == ShipmentStatus.Pending) {
            raise(ShipmentFulfilmentStartedDomainEvent(newId(), now, id, shipmentNumber, orderId))
        }
        moveTo(next, now)
    }

    private fun moveTo(next: ShipmentStatus, now: Instant) {
        status = next
        updatedAtUtc = now
    }

    companion object {
        fun forOrder(
            orderId: Uuid, customerId: Uuid, orderNumber: String, destination: Destination, now: Instant,
        ): Shipment {
            val id = newId()
            return Shipment(
                id = id,
                shipmentNumber = documentNumber("SHP", id, now),
                orderId = orderId,
                customerId = customerId,
                orderNumber = orderNumber,
                destination = destination,
                status = ShipmentStatus.Pending,
                carrier = null,
                trackingCode = null,
                createdAtUtc = now,
                updatedAtUtc = now,
                dispatchedAtUtc = null,
                deliveredAtUtc = null,
            )
        }

        /** The form in which a tracking code is stored; upper case can be longer than the input. */
        fun normalizeTrackingCode(trackingCode: String): String = trackingCode.trim().uppercase()
    }
}
