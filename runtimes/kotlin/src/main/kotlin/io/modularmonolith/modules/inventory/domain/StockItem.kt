package io.modularmonolith.modules.inventory.domain

import io.modularmonolith.common.domain.Entity
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.newId
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** What the warehouse holds of one product. Reserved units are still on hand but can no longer be sold. */
class StockItem(
    val id: Uuid,
    val productId: Uuid,
    val sku: String,
    val productName: String,
    quantityOnHand: Int,
    quantityReserved: Int,
    reorderThreshold: Int,
    isDiscontinued: Boolean,
    updatedAtUtc: Instant,
) : Entity() {
    var quantityOnHand: Int = quantityOnHand
        private set
    var quantityReserved: Int = quantityReserved
        private set
    var reorderThreshold: Int = reorderThreshold
        private set
    var isDiscontinued: Boolean = isDiscontinued
        private set
    var updatedAtUtc: Instant = updatedAtUtc
        private set

    val availableQuantity: Int get() = quantityOnHand - quantityReserved

    /** The ledger entry for the stock a new item starts with; an empty item has none. */
    fun openingMovement(): StockMovement? = if (quantityOnHand > 0) {
        movement(StockMovementType.InitialStock, quantityOnHand, "Opening stock", updatedAtUtc)
    } else {
        null
    }

    fun restock(quantity: Int, reference: String, now: Instant): Result<StockMovement> {
        if (isDiscontinued) return InventoryErrors.discontinuedRestock
        if (quantity <= 0) return InventoryErrors.invalidQuantity
        if (quantityOnHand > Int.MAX_VALUE - quantity) return InventoryErrors.stockCapacityExceeded
        quantityOnHand += quantity
        updatedAtUtc = now
        return Ok(
            movement(
                StockMovementType.Restock, quantity, reference.trim().ifEmpty { "Manual warehouse restock" }, now,
            ),
        )
    }

    /** A counted correction. It can never take away units that orders hold reserved. */
    fun adjust(quantityDelta: Int, newReorderThreshold: Int?, reason: String, now: Instant): Result<StockMovement> {
        val projected = quantityOnHand.toLong() + quantityDelta
        if (projected < quantityReserved) return InventoryErrors.negativeOnHand
        if (projected > Int.MAX_VALUE) return InventoryErrors.stockCapacityExceeded
        quantityOnHand = projected.toInt()
        if (newReorderThreshold != null) reorderThreshold = newReorderThreshold.coerceAtLeast(0)
        updatedAtUtc = now
        checkLowStock(now)
        return Ok(
            movement(
                StockMovementType.Adjustment, quantityDelta,
                reason.trim().ifEmpty { "Inventory cycle count adjustment" }, now,
            ),
        )
    }

    fun reserve(quantity: Int, orderNumber: String, now: Instant): Result<StockMovement> {
        if (quantity <= 0) return InventoryErrors.invalidQuantity
        if (availableQuantity < quantity) return InventoryErrors.insufficientStock(sku, quantity, availableQuantity)
        quantityReserved += quantity
        updatedAtUtc = now
        checkLowStock(now)
        return Ok(movement(StockMovementType.Reserved, -quantity, "Reserved for order $orderNumber", now))
    }

    fun releaseReservation(quantity: Int, orderNumber: String, now: Instant): StockMovement {
        val released = quantity.coerceIn(0, quantityReserved)
        quantityReserved -= released
        updatedAtUtc = now
        return movement(StockMovementType.Released, released, "Released from cancelled order $orderNumber", now)
    }

    /** The reserved units leave the warehouse. */
    fun commitDispatch(quantity: Int, shipmentNumber: String, now: Instant): StockMovement {
        val committed = quantity.coerceIn(0, quantityReserved)
        quantityReserved -= committed
        quantityOnHand = (quantityOnHand - committed).coerceAtLeast(0)
        updatedAtUtc = now
        return movement(StockMovementType.Dispatched, -committed, "Dispatched in shipment $shipmentNumber", now)
    }

    /**
     * Goods of a cancelled order were dispatched anyway. Its reservation is already released, so only the stock on
     * hand goes down; what other orders hold reserved stays theirs.
     */
    fun dispatchReleased(quantity: Int, shipmentNumber: String, now: Instant): StockMovement {
        val dispatched = quantity.coerceIn(0, quantityOnHand)
        quantityOnHand -= dispatched
        updatedAtUtc = now
        return movement(
            StockMovementType.Dispatched, -dispatched,
            "Dispatched in shipment $shipmentNumber after its order was cancelled", now,
        )
    }

    fun markDiscontinued(now: Instant) {
        isDiscontinued = true
        updatedAtUtc = now
    }

    private fun checkLowStock(now: Instant) {
        if (availableQuantity <= reorderThreshold && !isDiscontinued) {
            raise(
                LowStockDetectedDomainEvent(
                    newId(), now, productId, sku, productName, availableQuantity, reorderThreshold,
                ),
            )
        }
    }

    private fun movement(type: StockMovementType, delta: Int, reference: String, now: Instant) =
        StockMovement(id, productId, sku, type, delta, reference, now)

    companion object {
        /** The stock item of a product that has just gone on sale. */
        fun provision(
            productId: Uuid,
            sku: String,
            productName: String,
            openingQuantity: Int,
            reorderThreshold: Int,
            now: Instant,
        ) = StockItem(
            id = newId(),
            productId = productId,
            sku = sku.trim().uppercase(),
            productName = productName.trim(),
            quantityOnHand = openingQuantity.coerceAtLeast(0),
            quantityReserved = 0,
            reorderThreshold = reorderThreshold.coerceAtLeast(0),
            isDiscontinued = false,
            updatedAtUtc = now,
        )
    }
}
