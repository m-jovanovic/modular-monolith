package io.modularmonolith.modules.catalog.features

import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.ok
import io.modularmonolith.modules.catalog.database.CatalogQueries

fun ApiRoutes.getCategories(queries: CatalogQueries) = get("/api/catalog/categories", permission = null) {
    ok(queries.categories())
}
