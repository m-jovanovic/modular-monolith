package io.modularmonolith.modules.orders.features

import io.modularmonolith.common.eventbus.IntegrationEventHandler
import io.modularmonolith.modules.shipments.contracts.ShipmentDeliveredIntegrationEvent
import io.modularmonolith.modules.orders.database.OrdersDb
import kotlin.time.Clock

/** The shipment arrived. */
class MarkOrderDelivered(private val db: OrdersDb, private val clock: Clock) :
    IntegrationEventHandler<ShipmentDeliveredIntegrationEvent> {
    override suspend fun handle(event: ShipmentDeliveredIntegrationEvent) =
        db.applyToOrder(event.orderId) { it.markDelivered(clock.now()) }
}
