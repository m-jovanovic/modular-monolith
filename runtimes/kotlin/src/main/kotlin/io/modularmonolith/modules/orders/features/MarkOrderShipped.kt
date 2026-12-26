package io.modularmonolith.modules.orders.features

import io.modularmonolith.common.eventbus.IntegrationEventHandler
import io.modularmonolith.modules.shipments.contracts.ShipmentDispatchedIntegrationEvent
import io.modularmonolith.modules.orders.database.OrdersDb
import kotlin.time.Clock

/** The shipment left the warehouse. */
class MarkOrderShipped(private val db: OrdersDb, private val clock: Clock) :
    IntegrationEventHandler<ShipmentDispatchedIntegrationEvent> {
    override suspend fun handle(event: ShipmentDispatchedIntegrationEvent) =
        db.applyToOrder(event.orderId) { it.markShipped(event.carrier, event.trackingCode, clock.now()) }
}
