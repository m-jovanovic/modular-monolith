package io.modularmonolith.modules.inventory.features

import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.ok
import io.modularmonolith.common.web.problem
import io.modularmonolith.modules.inventory.database.InventoryQueries
import io.modularmonolith.modules.inventory.domain.InventoryErrors

fun ApiRoutes.getStockByProduct(queries: InventoryQueries) =
    get("/api/inventory/stock/{productId}", permission = null) {
        val productId = uuid("productId")
        queries.stockItem(productId)?.let { ok(it) } ?: problem(InventoryErrors.stockItemNotFound(productId))
    }
