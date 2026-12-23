package io.modularmonolith.modules.catalog.database

import io.modularmonolith.common.database.Database
import io.modularmonolith.common.database.Row
import io.modularmonolith.common.database.SqlFilters
import io.modularmonolith.common.domain.Money
import io.modularmonolith.common.database.PagedList
import io.modularmonolith.common.database.Paging
import kotlinx.serialization.Serializable
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** A category as the API returns it. */
@Serializable
data class CategoryResponse(
    val id: Uuid,
    val slug: String,
    val name: String,
    val description: String,
    val productCount: Int,
    val createdAtUtc: Instant,
)

/** A product as the API returns it. */
@Serializable
data class ProductResponse(
    val id: Uuid,
    val categoryId: Uuid,
    val categoryName: String,
    val sku: String,
    val name: String,
    val description: String,
    val unitPrice: Money,
    val currency: String,
    val weightGrams: Int,
    val status: String,
    val createdAtUtc: Instant,
    val updatedAtUtc: Instant,
)

/** The read side: queries that return what the API responds with, without loading aggregates. */
class CatalogQueries(private val database: Database) {
    suspend fun categories(): List<CategoryResponse> = database.query(
        """
        SELECT c.id, c.slug, c.name, c.description, COALESCE(p.product_count, 0) AS product_count, c.created_at_utc
        FROM catalog.categories c
        LEFT JOIN (
            SELECT category_id, COUNT(*)::int AS product_count FROM catalog.products GROUP BY category_id
        ) p ON p.category_id = c.id
        ORDER BY c.name
        """,
    ) { row ->
        CategoryResponse(
            id = row.uuid("id"),
            slug = row.string("slug"),
            name = row.string("name"),
            description = row.string("description"),
            productCount = row.int("product_count"),
            createdAtUtc = row.instant("created_at_utc"),
        )
    }

    suspend fun product(id: Uuid): ProductResponse? = database.queryOne(
        """
        SELECT $PRODUCT_COLUMNS
        FROM catalog.products p JOIN catalog.categories c ON c.id = p.category_id
        WHERE p.id = ?
        """,
        id, map = ::toProduct,
    )

    suspend fun products(
        search: String?, categoryId: Uuid?, status: String?, paging: Paging,
    ): PagedList<ProductResponse> {
        val filters = SqlFilters()
        if (categoryId != null) filters.add("p.category_id = ?", categoryId)
        if (status != null) filters.add("p.status = ?", status)
        if (search == null) return page(filters, paging)

        val pattern = "%$search%"
        filters.add("(p.name ILIKE ? OR p.sku ILIKE ?)", pattern, pattern)
        // The best plan for a text search depends on the term: the trigram indexes for a selective one, a scan for a
        // broad one. So a search is planned for its term instead of reusing a cached plan.
        return database.transaction {
            database.execute("SET LOCAL plan_cache_mode = force_custom_plan")
            page(filters, paging)
        }
    }

    /**
     * Reads the count and the page in one statement: one round trip and one snapshot. A page past the end still
     * returns the count, in a row without a product. The page is chosen before the category names are joined.
     */
    private suspend fun page(filters: SqlFilters, paging: Paging): PagedList<ProductResponse> {
        var totalCount = 0
        val products = database.query(
            """
            SELECT t.total_count, p.*
            FROM (SELECT COUNT(*)::int AS total_count FROM catalog.products p${filters.where}) t
            LEFT JOIN (
                SELECT $PRODUCT_COLUMNS
                FROM (
                    SELECT * FROM catalog.products p${filters.where}
                    ORDER BY p.created_at_utc DESC, p.id DESC LIMIT ? OFFSET ?
                ) p
                JOIN catalog.categories c ON c.id = p.category_id
            ) p ON true
            ORDER BY p.created_at_utc DESC, p.id DESC
            """,
            *filters.args.toTypedArray(), *filters.args.toTypedArray(), paging.pageSize, paging.offset,
        ) { row ->
            totalCount = row.int("total_count")
            row.uuidOrNull("id")?.let { toProduct(row) }
        }
        return PagedList(products.filterNotNull(), paging, totalCount)
    }

    private fun toProduct(row: Row) = ProductResponse(
        id = row.uuid("id"),
        categoryId = row.uuid("category_id"),
        categoryName = row.string("category_name"),
        sku = row.string("sku"),
        name = row.string("name"),
        description = row.string("description"),
        unitPrice = row.money("unit_price"),
        currency = row.string("currency"),
        weightGrams = row.int("weight_grams"),
        status = row.string("status"),
        createdAtUtc = row.instant("created_at_utc"),
        updatedAtUtc = row.instant("updated_at_utc"),
    )

    private companion object {
        const val PRODUCT_COLUMNS = """p.id, p.category_id, c.name AS category_name, p.sku, p.name, p.description,
               p.unit_price, p.currency, p.weight_grams, p.status, p.created_at_utc, p.updated_at_utc"""
    }
}
