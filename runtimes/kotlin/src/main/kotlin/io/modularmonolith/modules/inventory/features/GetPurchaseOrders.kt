package io.modularmonolith.modules.inventory.features

import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.ok
import io.modularmonolith.modules.inventory.database.InventoryQueries

fun ApiRoutes.getPurchaseOrders(queries: InventoryQueries) =
    get("/api/inventory/purchase-orders", permission = "inventory:modify") {
        ok(queries.purchaseOrders(queryText("status"), queryText("search"), paging()))
    }
