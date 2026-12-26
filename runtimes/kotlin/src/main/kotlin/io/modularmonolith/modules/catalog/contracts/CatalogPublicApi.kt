package io.modularmonolith.modules.catalog.contracts

import io.modularmonolith.common.domain.Money
import kotlin.uuid.Uuid

/** What other modules may ask Catalog directly, in their own process and transaction. */
interface CatalogPublicApi {
    /** The products among [productIds] that are on sale, by id. */
    suspend fun activeProducts(productIds: Collection<Uuid>): Map<Uuid, ProductSnapshot>
}

data class ProductSnapshot(
    val productId: Uuid,
    val sku: String,
    val name: String,
    val unitPrice: Money,
    val currency: String,
    val weightGrams: Int,
)
