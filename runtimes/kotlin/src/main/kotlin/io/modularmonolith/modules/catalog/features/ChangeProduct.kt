package io.modularmonolith.modules.catalog.features

import io.modularmonolith.common.domain.Done
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.getOrElse
import io.modularmonolith.modules.catalog.database.CatalogDb
import io.modularmonolith.modules.catalog.domain.Product
import io.modularmonolith.modules.catalog.domain.ProductErrors
import kotlin.uuid.Uuid

/** Loads the product under a row lock, applies [change] and saves it with its events, in one transaction. */
internal suspend fun CatalogDb.changeProduct(id: Uuid, change: (Product) -> Result<Unit>): Result<Unit> = transaction {
    val product = lockProduct(id) ?: return@transaction ProductErrors.notFound(id)
    change(product).getOrElse { return@transaction it }
    update(product)
    Done
}
