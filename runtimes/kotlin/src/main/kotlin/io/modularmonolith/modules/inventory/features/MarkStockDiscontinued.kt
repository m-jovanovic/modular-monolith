package io.modularmonolith.modules.inventory.features

import io.modularmonolith.common.eventbus.IntegrationEventHandler
import io.modularmonolith.modules.catalog.contracts.ProductDiscontinuedIntegrationEvent
import io.modularmonolith.modules.inventory.database.InventoryDb
import kotlin.time.Clock
import kotlin.uuid.Uuid

class MarkStockDiscontinued(private val db: InventoryDb, private val clock: Clock) {
    suspend fun handle(productId: Uuid) = db.transaction {
        db.lockId(productId)
        // Recorded even without a stock item: product-published may be handled after this event.
        db.recordDiscontinued(productId)
        val item = db.lockStockItem(productId) ?: return@transaction
        item.markDiscontinued(clock.now())
        db.save(listOf(item))
    }
}

class ProductDiscontinuedHandler(private val useCase: MarkStockDiscontinued) :
    IntegrationEventHandler<ProductDiscontinuedIntegrationEvent> {
    override suspend fun handle(event: ProductDiscontinuedIntegrationEvent) = useCase.handle(event.productId)
}
