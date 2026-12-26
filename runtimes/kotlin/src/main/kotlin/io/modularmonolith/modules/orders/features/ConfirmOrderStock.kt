package io.modularmonolith.modules.orders.features

import io.modularmonolith.common.eventbus.IntegrationEventHandler
import io.modularmonolith.modules.inventory.contracts.OrderStockReservedIntegrationEvent
import io.modularmonolith.modules.orders.database.OrdersDb
import kotlin.time.Clock

/** Inventory reserved every item, so the order is confirmed. */
class ConfirmOrderStock(private val db: OrdersDb, private val clock: Clock) :
    IntegrationEventHandler<OrderStockReservedIntegrationEvent> {
    override suspend fun handle(event: OrderStockReservedIntegrationEvent) =
        db.applyToOrder(event.orderId) { it.confirmStock(clock.now()) }
}
