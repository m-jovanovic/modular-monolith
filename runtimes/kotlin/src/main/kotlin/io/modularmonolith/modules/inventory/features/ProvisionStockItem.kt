package io.modularmonolith.modules.inventory.features

import io.modularmonolith.common.eventbus.IntegrationEventHandler
import io.modularmonolith.modules.catalog.contracts.ProductPublishedIntegrationEvent
import io.modularmonolith.modules.inventory.database.InventoryDb
import io.modularmonolith.modules.inventory.domain.StockItem
import kotlin.time.Clock
import kotlin.uuid.Uuid

/** Gives a product that went on sale its stock item. A repeated delivery finds the item and does nothing. */
class ProvisionStockItem(
    private val db: InventoryDb,
    private val openingStock: DemoOpeningStock,
    private val clock: Clock,
) {
    suspend fun handle(productId: Uuid, sku: String, productName: String) = db.transaction {
        db.lockId(productId)
        if (db.stockItemExists(productId)) return@transaction
        val now = clock.now()
        val opening = openingStock.levelFor(sku)
        val item = StockItem.provision(productId, sku, productName, opening.quantity, opening.reorderThreshold, now)
        // product-discontinued was handled before this event.
        if (db.wasDiscontinued(productId)) item.markDiscontinued(now)
        db.insert(item)
        db.insertMovements(listOfNotNull(item.openingMovement()))
    }
}

class ProductPublishedHandler(private val useCase: ProvisionStockItem) :
    IntegrationEventHandler<ProductPublishedIntegrationEvent> {
    override suspend fun handle(event: ProductPublishedIntegrationEvent) =
        useCase.handle(event.productId, event.sku, event.name)
}
