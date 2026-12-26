package io.modularmonolith.modules.shipments.features

import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.ok
import io.modularmonolith.common.web.problem
import io.modularmonolith.modules.shipments.database.ShipmentsQueries
import io.modularmonolith.modules.shipments.domain.ShipmentErrors

fun ApiRoutes.getShipmentById(queries: ShipmentsQueries) = get("/api/shipments/{id}", permission = "shipments:read") {
    val id = uuid("id")
    queries.shipment(id, user.shipmentScope())?.let { ok(it) } ?: problem(ShipmentErrors.notFound(id))
}
