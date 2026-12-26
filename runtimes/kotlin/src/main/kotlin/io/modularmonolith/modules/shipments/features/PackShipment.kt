package io.modularmonolith.modules.shipments.features

import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.notEmpty
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.toNoContent
import io.modularmonolith.modules.shipments.database.ShipmentsDb
import kotlin.time.Clock
import kotlin.uuid.Uuid

class PackShipment(private val db: ShipmentsDb, private val clock: Clock) {
    suspend fun handle(shipmentId: Uuid): Result<Unit> {
        validate { field("ShipmentId", shipmentId).notEmpty() }?.let { return it }
        return db.changeShipment(shipmentId) { it.pack(clock.now()) }
    }
}

fun ApiRoutes.packShipment(useCase: PackShipment) =
    post("/api/shipments/{id}/pack", permission = "shipments:manage") {
        useCase.handle(uuid("id")).toNoContent()
    }
