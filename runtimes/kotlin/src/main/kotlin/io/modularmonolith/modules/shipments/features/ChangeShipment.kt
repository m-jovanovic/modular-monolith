package io.modularmonolith.modules.shipments.features

import io.modularmonolith.common.domain.Done
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.getOrElse
import io.modularmonolith.modules.shipments.database.ShipmentsDb
import io.modularmonolith.modules.shipments.domain.Shipment
import io.modularmonolith.modules.shipments.domain.ShipmentErrors
import kotlin.uuid.Uuid

/** Loads the shipment under a row lock, applies [change] and saves it with its events, in one transaction. */
internal suspend fun ShipmentsDb.changeShipment(id: Uuid, change: (Shipment) -> Result<Unit>): Result<Unit> =
    transaction {
        val shipment = lockShipment(id) ?: return@transaction ShipmentErrors.notFound(id)
        change(shipment).getOrElse { return@transaction it }
        update(shipment)
        Done
    }
