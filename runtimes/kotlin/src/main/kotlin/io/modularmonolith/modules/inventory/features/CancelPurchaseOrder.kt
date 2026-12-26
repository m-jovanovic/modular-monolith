package io.modularmonolith.modules.inventory.features

import io.modularmonolith.common.domain.Done
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.getOrElse
import io.modularmonolith.common.domain.notEmpty
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.toNoContent
import io.modularmonolith.modules.inventory.database.InventoryDb
import io.modularmonolith.modules.inventory.domain.PurchaseOrderErrors
import kotlin.time.Clock
import kotlin.uuid.Uuid

class CancelPurchaseOrder(private val db: InventoryDb, private val clock: Clock) {
    suspend fun handle(orderId: Uuid): Result<Unit> {
        validate { field("Id", orderId).notEmpty() }?.let { return it }
        return db.transaction {
            val order = db.lockPurchaseOrder(orderId) ?: return@transaction PurchaseOrderErrors.notFound
            order.cancel(clock.now()).getOrElse { return@transaction it }
            db.update(order)
            Done
        }
    }
}

fun ApiRoutes.cancelPurchaseOrder(useCase: CancelPurchaseOrder) =
    post("/api/inventory/purchase-orders/{id}/cancel", permission = "inventory:modify") {
        useCase.handle(uuid("id")).toNoContent()
    }
