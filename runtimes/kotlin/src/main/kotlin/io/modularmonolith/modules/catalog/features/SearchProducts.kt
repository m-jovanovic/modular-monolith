package io.modularmonolith.modules.catalog.features

import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.ok
import io.modularmonolith.modules.catalog.database.CatalogQueries

fun ApiRoutes.searchProducts(queries: CatalogQueries) = get("/api/catalog/products", permission = null) {
    ok(
        queries.products(
            search = query("search")?.trim()?.ifEmpty { null },
            categoryId = queryUuid("categoryId"),
            status = query("status")?.trim()?.ifEmpty { null },
            paging = paging(),
        ),
    )
}
