package io.modularmonolith.modules.inventory.features

import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.between
import io.modularmonolith.common.domain.maxCodePoints
import io.modularmonolith.common.domain.notBlank
import io.modularmonolith.common.domain.notEmpty
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.created
import io.modularmonolith.common.web.toReply
import io.modularmonolith.modules.inventory.database.InventoryDb
import io.modularmonolith.modules.inventory.domain.InventoryErrors
import io.modularmonolith.modules.inventory.domain.PurchaseOrder
import io.modularmonolith.modules.inventory.domain.PurchaseOrderErrors
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.uuid.Uuid

class CreatePurchaseOrder(private val db: InventoryDb, private val clock: Clock) {
    @Serializable
    data class Command(val productId: Uuid = Uuid.NIL, val supplier: String = "", val quantity: Int = 0)

    suspend fun handle(command: Command): Result<Uuid> {
        val supplier = command.supplier.trim()
        validate {
            field("ProductId", command.productId).notEmpty()
            field("Supplier", supplier).notBlank().maxCodePoints(PurchaseOrder.SUPPLIER_MAX_LENGTH)
            field("Quantity", command.quantity).between(1..PurchaseOrder.MAX_QUANTITY)
        }?.let { return it }

        return db.transaction {
            // Locked, so the product cannot be discontinued between this check and the insert.
            val item = db.lockStockItem(command.productId)
                ?: return@transaction InventoryErrors.stockItemNotFound(command.productId)
            if (item.isDiscontinued) return@transaction PurchaseOrderErrors.discontinued
            val order = PurchaseOrder.open(item.productId, supplier, command.quantity, clock.now())
            db.insert(order)
            Ok(order.id)
        }
    }
}

@Serializable
private class PurchaseOrderCreated(val purchaseOrderId: Uuid)

fun ApiRoutes.createPurchaseOrder(useCase: CreatePurchaseOrder) =
    post("/api/inventory/purchase-orders", permission = "inventory:modify") {
        useCase.handle(body()).toReply { id ->
            created("/api/inventory/purchase-orders", PurchaseOrderCreated(id))
        }
    }
