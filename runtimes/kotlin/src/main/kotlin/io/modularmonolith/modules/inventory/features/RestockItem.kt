package io.modularmonolith.modules.inventory.features

import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.greaterThan
import io.modularmonolith.common.domain.maxLength
import io.modularmonolith.common.domain.notEmpty
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.toNoContent
import io.modularmonolith.modules.inventory.database.InventoryDb
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.uuid.Uuid

class RestockItem(private val db: InventoryDb, private val clock: Clock) {
    @Serializable
    data class Command(val quantity: Int = 0, val reference: String = "")

    suspend fun handle(productId: Uuid, command: Command): Result<Unit> {
        validate {
            field("ProductId", productId).notEmpty()
            field("Quantity", command.quantity).greaterThan(0)
            field("Reference", command.reference).maxLength(250)
        }?.let { return it }
        return db.changeStock(productId) { it.restock(command.quantity, command.reference, clock.now()) }
    }
}

fun ApiRoutes.restockItem(useCase: RestockItem) =
    post("/api/inventory/stock/{productId}/restock", permission = "inventory:modify") {
        useCase.handle(uuid("productId"), body()).toNoContent()
    }
