package io.modularmonolith.modules.inventory.features

import io.modularmonolith.common.domain.Done
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.getOrElse
import io.modularmonolith.modules.inventory.database.InventoryDb
import io.modularmonolith.modules.inventory.domain.InventoryErrors
import io.modularmonolith.modules.inventory.domain.StockItem
import io.modularmonolith.modules.inventory.domain.StockMovement
import kotlin.uuid.Uuid

/** Locks the stock item, applies [change] and saves the item with its ledger entry and events, in one transaction. */
internal suspend fun InventoryDb.changeStock(
    productId: Uuid,
    change: (StockItem) -> Result<StockMovement>,
): Result<Unit> = transaction {
    val item = lockStockItem(productId) ?: return@transaction InventoryErrors.stockItemNotFound(productId)
    val movement = change(item).getOrElse { return@transaction it }
    save(listOf(item), listOf(movement))
    Done
}
