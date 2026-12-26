package io.modularmonolith.modules.inventory.features

import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.ok
import io.modularmonolith.modules.inventory.database.InventoryQueries

fun ApiRoutes.getInventoryOverview(queries: InventoryQueries) = get("/api/inventory/overview", permission = null) {
    ok(queries.overview(includePurchaseOrders = hasPermission("inventory:modify")))
}
