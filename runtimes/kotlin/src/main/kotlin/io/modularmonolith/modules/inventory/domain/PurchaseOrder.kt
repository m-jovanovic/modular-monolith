package io.modularmonolith.modules.inventory.domain

import io.modularmonolith.common.domain.Done
import io.modularmonolith.common.domain.Entity
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.newId
import kotlin.time.Instant
import kotlin.uuid.Uuid

enum class PurchaseOrderStatus { Open, PartiallyReceived, Received, Cancelled }

/** Units ordered from a supplier, received in one or more deliveries. */
class PurchaseOrder(
    val id: Uuid,
    val productId: Uuid,
    val supplier: String,
    val orderedQuantity: Int,
    receivedQuantity: Int,
    status: PurchaseOrderStatus,
    val createdAtUtc: Instant,
    updatedAtUtc: Instant,
) : Entity() {
    var receivedQuantity: Int = receivedQuantity
        private set
    var status: PurchaseOrderStatus = status
        private set
    var updatedAtUtc: Instant = updatedAtUtc
        private set

    fun receive(quantity: Int, now: Instant): Result<Unit> {
        if (status == PurchaseOrderStatus.Received || status == PurchaseOrderStatus.Cancelled) {
            return PurchaseOrderErrors.closed
        }
        if (quantity > orderedQuantity - receivedQuantity) return PurchaseOrderErrors.overReceipt
        receivedQuantity += quantity
        status = if (receivedQuantity == orderedQuantity) {
            PurchaseOrderStatus.Received
        } else {
            PurchaseOrderStatus.PartiallyReceived
        }
        updatedAtUtc = now
        return Done
    }

    /** Gives up the outstanding balance; what already arrived stays. Cancelling twice changes nothing. */
    fun cancel(now: Instant): Result<Unit> {
        if (status == PurchaseOrderStatus.Received) return PurchaseOrderErrors.closed
        if (status != PurchaseOrderStatus.Cancelled) {
            status = PurchaseOrderStatus.Cancelled
            updatedAtUtc = now
        }
        return Done
    }

    companion object {
        const val MAX_QUANTITY = 1_000_000
        const val SUPPLIER_MAX_LENGTH = 120
        const val REFERENCE_MAX_LENGTH = 100

        fun open(productId: Uuid, supplier: String, quantity: Int, now: Instant) = PurchaseOrder(
            newId(), productId, supplier.trim(), quantity, 0, PurchaseOrderStatus.Open, now, now,
        )
    }
}
