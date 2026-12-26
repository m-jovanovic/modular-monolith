package io.modularmonolith.modules.shipments.features

import io.modularmonolith.common.eventbus.EventBus
import io.modularmonolith.common.eventbus.IntegrationEventHandler
import io.modularmonolith.common.outbox.DomainEventHandler
import io.modularmonolith.modules.orders.contracts.OrderCancelledIntegrationEvent
import io.modularmonolith.modules.shipments.contracts.OrderCancellationAcceptedIntegrationEvent
import io.modularmonolith.modules.shipments.database.ShipmentsDb
import io.modularmonolith.modules.shipments.domain.OrderCancellation
import io.modularmonolith.modules.shipments.domain.OrderCancellationAcceptedDomainEvent
import kotlin.time.Clock

/**
 * Decides whether an order is still cancelled or already being fulfilled. The order lock keeps a late stock
 * reservation out, and the row lock the warehouse. A refusal raises nothing: Orders hears that fulfilment started.
 */
class CancelShipmentByOrder(private val db: ShipmentsDb, private val clock: Clock) :
    IntegrationEventHandler<OrderCancelledIntegrationEvent> {
    override suspend fun handle(event: OrderCancelledIntegrationEvent) = db.transaction {
        db.lockOrder(event.orderId)
        if (!db.isOrderCancelled(event.orderId)) decide(event)
    }

    private suspend fun decide(event: OrderCancelledIntegrationEvent) {
        val shipment = db.lockShipmentOfOrder(event.orderId)
        val accepted = OrderCancellation.decide(event.orderId, event.orderNumber, shipment, clock.now()) ?: return
        shipment?.let { db.update(it) }
        db.insert(accepted)
    }
}

class OrderCancellationAcceptedHandler(private val bus: EventBus) :
    DomainEventHandler<OrderCancellationAcceptedDomainEvent> {
    override suspend fun handle(event: OrderCancellationAcceptedDomainEvent) = bus.publish(
        with(event) { OrderCancellationAcceptedIntegrationEvent(id, occurredOnUtc, orderId, orderNumber) },
    )
}
