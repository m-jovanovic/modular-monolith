package io.modularmonolith.modules.catalog.features

import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.ok
import io.modularmonolith.common.web.problem
import io.modularmonolith.modules.catalog.database.CatalogQueries
import io.modularmonolith.modules.catalog.domain.ProductErrors

fun ApiRoutes.getProductById(queries: CatalogQueries) = get("/api/catalog/products/{id}", permission = null) {
    val id = uuid("id")
    queries.product(id)?.let { ok(it) } ?: problem(ProductErrors.notFound(id))
}
