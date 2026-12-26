package io.modularmonolith.modules.catalog.database

import io.modularmonolith.common.database.Database
import io.modularmonolith.common.database.uuidArray
import io.modularmonolith.modules.catalog.contracts.CatalogPublicApi
import io.modularmonolith.modules.catalog.contracts.ProductSnapshot
import kotlin.uuid.Uuid

/** Answers the other modules from this module's own tables. */
class CatalogPublicQueries(private val database: Database) : CatalogPublicApi {
    override suspend fun activeProducts(productIds: Collection<Uuid>): Map<Uuid, ProductSnapshot> {
        if (productIds.isEmpty()) return emptyMap()
        return database.query(
            """
            SELECT id, sku, name, unit_price, currency, weight_grams
            FROM catalog.products WHERE id = ANY(?) AND status = 'Active'
            """,
            uuidArray(productIds),
        ) { row ->
            ProductSnapshot(
                productId = row.uuid("id"),
                sku = row.string("sku"),
                name = row.string("name"),
                unitPrice = row.money("unit_price"),
                currency = row.string("currency"),
                weightGrams = row.int("weight_grams"),
            )
        }.associateBy { it.productId }
    }
}
