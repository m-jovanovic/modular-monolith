package io.modularmonolith.modules.shipments.features

import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.notEmpty
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.eventbus.EventBus
import io.modularmonolith.common.outbox.DomainEventHandler
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.toNoContent
import io.modularmonolith.modules.shipments.contracts.ShipmentFulfilmentStartedIntegrationEvent
import io.modularmonolith.modules.shipments.database.ShipmentsDb
import io.modularmonolith.modules.shipments.domain.ShipmentFulfilmentStartedDomainEvent
import kotlin.time.Clock
import kotlin.uuid.Uuid

class StartShipmentPicking(private val db: ShipmentsDb, private val clock: Clock) {
    suspend fun handle(shipmentId: Uuid): Result<Unit> {
        validate { field("ShipmentId", shipmentId).notEmpty() }?.let { return it }
        return db.changeShipment(shipmentId) { it.startPicking(clock.now()) }
    }
}

/** Packing or dispatching a pending shipment raises this event as well. */
class ShipmentFulfilmentStartedHandler(private val bus: EventBus) :
    DomainEventHandler<ShipmentFulfilmentStartedDomainEvent> {
    override suspend fun handle(event: ShipmentFulfilmentStartedDomainEvent) = bus.publish(
        with(event) { ShipmentFulfilmentStartedIntegrationEvent(id, occurredOnUtc, shipmentId, shipmentNumber, orderId) },
    )
}

fun ApiRoutes.startShipmentPicking(useCase: StartShipmentPicking) =
    post("/api/shipments/{id}/start-picking", permission = "shipments:manage") {
        useCase.handle(uuid("id")).toNoContent()
    }
