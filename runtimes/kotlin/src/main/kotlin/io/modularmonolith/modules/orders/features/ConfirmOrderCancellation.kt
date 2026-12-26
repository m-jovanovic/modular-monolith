package io.modularmonolith.modules.orders.features

import io.modularmonolith.common.eventbus.IntegrationEventHandler
import io.modularmonolith.modules.shipments.contracts.OrderCancellationAcceptedIntegrationEvent
import io.modularmonolith.modules.orders.database.OrdersDb
import kotlin.time.Clock

/** Shipments accepted the cancellation: nothing was or will be picked, so the order is cancelled for good. */
class ConfirmOrderCancellation(private val db: OrdersDb, private val clock: Clock) :
    IntegrationEventHandler<OrderCancellationAcceptedIntegrationEvent> {
    override suspend fun handle(event: OrderCancellationAcceptedIntegrationEvent) =
        db.applyToOrder(event.orderId) { it.confirmCancellation(clock.now()) }
}
