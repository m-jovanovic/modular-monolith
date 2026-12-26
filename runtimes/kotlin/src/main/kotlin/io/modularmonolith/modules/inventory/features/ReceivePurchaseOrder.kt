package io.modularmonolith.modules.inventory.features

import io.modularmonolith.common.domain.Done
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.between
import io.modularmonolith.common.domain.getOrElse
import io.modularmonolith.common.domain.maxCodePoints
import io.modularmonolith.common.domain.notBlank
import io.modularmonolith.common.domain.notEmpty
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.toNoContent
import io.modularmonolith.modules.inventory.database.InventoryDb
import io.modularmonolith.modules.inventory.domain.PurchaseOrder
import io.modularmonolith.modules.inventory.domain.PurchaseOrderErrors
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.uuid.Uuid

class ReceivePurchaseOrder(private val db: InventoryDb, private val clock: Clock) {
    @Serializable
    data class Command(val quantity: Int = 0, val receiptReference: String = "")

    suspend fun handle(orderId: Uuid, command: Command): Result<Unit> {
        val reference = command.receiptReference.trim()
        validate {
            field("Id", orderId).notEmpty()
            field("Quantity", command.quantity).between(1..PurchaseOrder.MAX_QUANTITY)
            field("ReceiptReference", reference).notBlank().maxCodePoints(PurchaseOrder.REFERENCE_MAX_LENGTH)
        }?.let { return it }
        return db.transaction { receive(orderId, reference, command.quantity) }
    }

    private suspend fun receive(orderId: Uuid, reference: String, quantity: Int): Result<Unit> {
        // The order lock comes first: a concurrent copy of this delivery then finds the receipt below.
        val order = db.lockPurchaseOrder(orderId) ?: return PurchaseOrderErrors.notFound
        db.receiptQuantity(orderId, reference)?.let {
            return if (it == quantity) Done else PurchaseOrderErrors.receiptConflict
        }
        val item = checkNotNull(db.lockStockItem(order.productId)) { "Purchase order $orderId has no stock item." }
        if (item.isDiscontinued) return PurchaseOrderErrors.discontinued
        if (item.quantityOnHand > Int.MAX_VALUE - quantity) return PurchaseOrderErrors.stockCapacityExceeded
        // Every refusal is above this line or changes nothing: a returned error still commits.
        val now = clock.now()
        order.receive(quantity, now).getOrElse { return it }
        val movement = item.restock(quantity, reference, now).getOrElse { return it }
        db.update(order)
        db.insertReceipt(orderId, reference, quantity)
        db.save(listOf(item), listOf(movement))
        return Done
    }
}

fun ApiRoutes.receivePurchaseOrder(useCase: ReceivePurchaseOrder) =
    post("/api/inventory/purchase-orders/{id}/receive", permission = "inventory:modify") {
        useCase.handle(uuid("id"), body()).toNoContent()
    }
