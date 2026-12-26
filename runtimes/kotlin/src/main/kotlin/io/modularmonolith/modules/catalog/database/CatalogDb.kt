package io.modularmonolith.modules.catalog.database

import io.modularmonolith.common.database.Database
import io.modularmonolith.common.database.Row
import io.modularmonolith.common.outbox.Outbox
import io.modularmonolith.modules.catalog.domain.Product
import io.modularmonolith.modules.catalog.domain.ProductStatus
import io.modularmonolith.modules.catalog.domain.Category
import kotlin.uuid.Uuid

/** Reads and writes the module's aggregates. Every write also saves the events the aggregate raised. */
class CatalogDb(private val database: Database, private val outbox: Outbox) {
    suspend fun <T> transaction(block: suspend () -> T): T = database.transaction(block)

    suspend fun categoryExists(id: Uuid): Boolean =
        database.isTrue("SELECT EXISTS (SELECT 1 FROM catalog.categories WHERE id = ?)", id)

    suspend fun slugExists(slug: String): Boolean =
        database.isTrue("SELECT EXISTS (SELECT 1 FROM catalog.categories WHERE slug = ?)", slug)

    suspend fun insert(category: Category) = with(category) {
        database.execute(
            "INSERT INTO catalog.categories (id, slug, name, description, created_at_utc) VALUES (?, ?, ?, ?, ?)",
            id, slug, name, description, createdAtUtc,
        )
        outbox.saveEvents(this)
    }

    suspend fun skuExists(sku: String): Boolean =
        database.isTrue("SELECT EXISTS (SELECT 1 FROM catalog.products WHERE sku = ?)", sku)

    /** Locks the row until the transaction ends, so two changes of one product run one after the other. */
    suspend fun lockProduct(id: Uuid): Product? = database.queryOne(
        """
        SELECT id, category_id, sku, name, description, unit_price, currency, weight_grams, status,
               created_at_utc, updated_at_utc
        FROM catalog.products WHERE id = ? FOR UPDATE
        """,
        id, map = ::toProduct,
    )

    suspend fun insert(product: Product) = with(product) {
        database.execute(
            """
            INSERT INTO catalog.products (id, category_id, sku, name, description, unit_price, currency, weight_grams,
                                          status, created_at_utc, updated_at_utc)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            id, categoryId, sku, name, description, unitPrice, currency, weightGrams, status, createdAtUtc,
            updatedAtUtc,
        )
        outbox.saveEvents(this)
    }

    suspend fun update(product: Product) = with(product) {
        database.execute(
            """
            UPDATE catalog.products
            SET name = ?, description = ?, unit_price = ?, weight_grams = ?, status = ?, updated_at_utc = ?
            WHERE id = ?
            """,
            name, description, unitPrice, weightGrams, status, updatedAtUtc, id,
        )
        outbox.saveEvents(this)
    }

    private fun toProduct(row: Row) = Product(
        id = row.uuid("id"),
        categoryId = row.uuid("category_id"),
        sku = row.string("sku"),
        name = row.string("name"),
        description = row.string("description"),
        unitPrice = row.money("unit_price"),
        currency = row.string("currency"),
        weightGrams = row.int("weight_grams"),
        status = ProductStatus.valueOf(row.string("status")),
        createdAtUtc = row.instant("created_at_utc"),
        updatedAtUtc = row.instant("updated_at_utc"),
    )

    companion object {
        const val SLUG_INDEX = "ix_categories_slug"
        const val SKU_INDEX = "ix_products_sku"
    }
}
