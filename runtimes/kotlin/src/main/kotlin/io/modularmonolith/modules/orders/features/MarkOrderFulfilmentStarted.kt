package io.modularmonolith.modules.orders.features

import io.modularmonolith.common.eventbus.IntegrationEventHandler
import io.modularmonolith.modules.shipments.contracts.ShipmentFulfilmentStartedIntegrationEvent
import io.modularmonolith.modules.orders.database.OrdersDb
import kotlin.time.Clock

/** The warehouse started on the order, which ends the time to cancel it and refuses a pending cancellation. */
class MarkOrderFulfilmentStarted(private val db: OrdersDb, private val clock: Clock) :
    IntegrationEventHandler<ShipmentFulfilmentStartedIntegrationEvent> {
    override suspend fun handle(event: ShipmentFulfilmentStartedIntegrationEvent) =
        db.applyToOrder(event.orderId) { it.markFulfilmentStarted(clock.now()) }
}
