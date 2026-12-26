package io.modularmonolith.modules.shipments.features

import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.notEmpty
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.eventbus.EventBus
import io.modularmonolith.common.outbox.DomainEventHandler
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.toNoContent
import io.modularmonolith.modules.shipments.contracts.ShipmentDeliveredIntegrationEvent
import io.modularmonolith.modules.shipments.database.ShipmentsDb
import io.modularmonolith.modules.shipments.domain.ShipmentDeliveredDomainEvent
import kotlin.time.Clock
import kotlin.uuid.Uuid

class ConfirmShipmentDelivery(private val db: ShipmentsDb, private val clock: Clock) {
    suspend fun handle(shipmentId: Uuid): Result<Unit> {
        validate { field("ShipmentId", shipmentId).notEmpty() }?.let { return it }
        return db.changeShipment(shipmentId) { it.confirmDelivery(clock.now()) }
    }
}

class ShipmentDeliveredHandler(private val bus: EventBus) : DomainEventHandler<ShipmentDeliveredDomainEvent> {
    override suspend fun handle(event: ShipmentDeliveredDomainEvent) = bus.publish(
        with(event) {
            ShipmentDeliveredIntegrationEvent(id, occurredOnUtc, shipmentId, shipmentNumber, orderId, deliveredAtUtc)
        },
    )
}

fun ApiRoutes.confirmShipmentDelivery(useCase: ConfirmShipmentDelivery) =
    post("/api/shipments/{id}/deliver", permission = "shipments:manage") {
        useCase.handle(uuid("id")).toNoContent()
    }
