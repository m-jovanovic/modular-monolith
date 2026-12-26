package io.modularmonolith.modules.inventory.features

import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.ok
import io.modularmonolith.modules.inventory.database.InventoryQueries

fun ApiRoutes.getStockItems(queries: InventoryQueries) = get("/api/inventory/stock", permission = null) {
    ok(
        queries.stockItems(
            lowStockOnly = queryBoolean("lowStockOnly") ?: false,
            status = queryText("status"),
            search = queryText("search"),
            lowStockFirst = queryBoolean("lowStockFirst") ?: false,
            paging = paging(),
        ),
    )
}
