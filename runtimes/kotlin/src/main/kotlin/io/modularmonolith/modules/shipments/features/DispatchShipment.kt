package io.modularmonolith.modules.shipments.features

import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.maxLength
import io.modularmonolith.common.domain.notBlank
import io.modularmonolith.common.domain.notEmpty
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.eventbus.EventBus
import io.modularmonolith.common.outbox.DomainEventHandler
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.toNoContent
import io.modularmonolith.modules.shipments.contracts.ShipmentDispatchedIntegrationEvent
import io.modularmonolith.modules.shipments.database.ShipmentsDb
import io.modularmonolith.modules.shipments.domain.Shipment
import io.modularmonolith.modules.shipments.domain.ShipmentDispatchedDomainEvent
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.uuid.Uuid

class DispatchShipment(private val db: ShipmentsDb, private val clock: Clock) {
    @Serializable
    data class Command(val carrier: String = "", val trackingCode: String = "")

    suspend fun handle(shipmentId: Uuid, command: Command): Result<Unit> {
        validate {
            field("ShipmentId", shipmentId).notEmpty()
            field("Carrier", command.carrier).notBlank().maxLength(80)
            field("TrackingCode", Shipment.normalizeTrackingCode(command.trackingCode)).maxLength(80)
        }?.let { return it }
        return db.changeShipment(shipmentId) { it.dispatch(command.carrier, command.trackingCode, clock.now()) }
    }
}

class ShipmentDispatchedHandler(private val bus: EventBus) : DomainEventHandler<ShipmentDispatchedDomainEvent> {
    override suspend fun handle(event: ShipmentDispatchedDomainEvent) = bus.publish(
        with(event) {
            ShipmentDispatchedIntegrationEvent(
                id, occurredOnUtc, shipmentId, shipmentNumber, orderId, carrier, trackingCode,
            )
        },
    )
}

fun ApiRoutes.dispatchShipment(useCase: DispatchShipment) =
    post("/api/shipments/{id}/dispatch", permission = "shipments:manage") {
        useCase.handle(uuid("id"), body()).toNoContent()
    }
