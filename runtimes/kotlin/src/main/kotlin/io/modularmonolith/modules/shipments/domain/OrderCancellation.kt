package io.modularmonolith.modules.shipments.domain

import io.modularmonolith.common.domain.Entity
import io.modularmonolith.common.domain.newId
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * The accepted cancellation of an order. Its row stays as a tombstone, so a stock reservation that is handled later
 * creates no shipment.
 */
class OrderCancellation private constructor(val orderId: Uuid) : Entity() {
    companion object {
        /**
         * Shipments is the one place that decides between a cancellation and the start of fulfilment. It accepts while
         * the shipment is pending or does not exist yet, and cancels that [shipment]. Null means refused.
         */
        fun decide(orderId: Uuid, orderNumber: String, shipment: Shipment?, now: Instant): OrderCancellation? {
            if (shipment != null && !shipment.cancelBeforeFulfilment(now)) return null
            return OrderCancellation(orderId).apply {
                raise(OrderCancellationAcceptedDomainEvent(newId(), now, orderId, orderNumber))
            }
        }
    }
}
