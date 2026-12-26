package io.modularmonolith.modules.shipments.features

import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.ok
import io.modularmonolith.modules.shipments.database.ShipmentsQueries

fun ApiRoutes.getShipments(queries: ShipmentsQueries) = get("/api/shipments", permission = "shipments:read") {
    ok(
        queries.shipments(
            customerId = user.shipmentScope(),
            status = queryText("status"),
            search = queryText("search"),
            paging = paging(),
        ),
    )
}
