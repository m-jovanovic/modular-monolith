package io.modularmonolith.modules.orders.features

import io.modularmonolith.common.eventbus.IntegrationEventHandler
import io.modularmonolith.modules.inventory.contracts.OrderStockRejectedIntegrationEvent
import io.modularmonolith.modules.orders.database.OrdersDb
import kotlin.time.Clock

/** Inventory could not reserve every item, so the order ends as rejected. */
class RejectOrderStock(private val db: OrdersDb, private val clock: Clock) :
    IntegrationEventHandler<OrderStockRejectedIntegrationEvent> {
    override suspend fun handle(event: OrderStockRejectedIntegrationEvent) =
        db.applyToOrder(event.orderId) { it.rejectStock(event.reason, clock.now()) }
}
