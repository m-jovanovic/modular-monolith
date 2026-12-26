package io.modularmonolith.modules.inventory.features

import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.ok
import io.modularmonolith.modules.inventory.database.InventoryQueries

private const val DEFAULT_LIMIT = 50
private const val MAX_LIMIT = 200

fun ApiRoutes.getStockMovements(queries: InventoryQueries) =
    get("/api/inventory/movements", permission = "inventory:read") {
        val limit = (queryInt("limit") ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        ok(queries.movements(queryUuid("productId"), limit))
    }
