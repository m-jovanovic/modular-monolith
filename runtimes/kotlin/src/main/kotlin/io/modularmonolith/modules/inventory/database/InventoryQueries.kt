package io.modularmonolith.modules.inventory.database

import io.modularmonolith.common.database.Database
import io.modularmonolith.common.database.PagedList
import io.modularmonolith.common.database.Paging
import io.modularmonolith.common.database.Row
import io.modularmonolith.common.database.SqlFilters
import kotlinx.serialization.Serializable
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** A stock item as the API returns it. */
@Serializable
data class StockItemResponse(
    val id: Uuid,
    val productId: Uuid,
    val sku: String,
    val productName: String,
    val quantityOnHand: Int,
    val quantityReserved: Int,
    val availableQuantity: Int,
    val reorderThreshold: Int,
    val isLowStock: Boolean,
    val isDiscontinued: Boolean,
    val updatedAtUtc: Instant,
)

@Serializable
data class StockMovementResponse(
    val id: Uuid,
    val productId: Uuid,
    val sku: String,
    val movementType: String,
    val quantityDelta: Int,
    val reference: String,
    val occurredAtUtc: Instant,
)

@Serializable
data class PurchaseOrderResponse(
    val id: Uuid,
    val productId: Uuid,
    val sku: String,
    val productName: String,
    val supplier: String,
    val orderedQuantity: Int,
    val receivedQuantity: Int,
    val status: String,
    val createdAtUtc: Instant,
    val updatedAtUtc: Instant,
)

/** The read side: queries that return what the API responds with, without loading aggregates. */
class InventoryQueries(private val database: Database) {
    suspend fun stockItem(productId: Uuid): StockItemResponse? = database.queryOne(
        "SELECT $STOCK_COLUMNS FROM inventory.stock_items WHERE product_id = ?", productId, map = ::toStockItem,
    )

    /**
     * Reads the count and the page in one statement, so both come from one snapshot. A page past the end still
     * returns the count, in a row without an item.
     */
    suspend fun stockItems(lowStockOnly: Boolean, paging: Paging): PagedList<StockItemResponse> {
        val where = if (lowStockOnly) " WHERE $LOW_STOCK" else ""
        var totalCount = 0
        val items = database.query(
            """
            SELECT t.total_count, s.*
            FROM (SELECT COUNT(*)::int AS total_count FROM inventory.stock_items$where) t
            LEFT JOIN (
                SELECT $STOCK_COLUMNS FROM inventory.stock_items$where ORDER BY sku LIMIT ? OFFSET ?
            ) s ON true
            ORDER BY s.sku
            """,
            paging.pageSize, paging.offset,
        ) { row ->
            totalCount = row.int("total_count")
            row.uuidOrNull("id")?.let { toStockItem(row) }
        }
        return PagedList(items.filterNotNull(), paging, totalCount)
    }

    suspend fun movements(productId: Uuid?, limit: Int): List<StockMovementResponse> {
        val filters = SqlFilters()
        if (productId != null) filters.add("product_id = ?", productId)
        return database.query(
            """
            SELECT id, product_id, sku, movement_type, quantity_delta, reference, occurred_at_utc
            FROM inventory.stock_movements${filters.where}
            ORDER BY occurred_at_utc DESC, sku, movement_type LIMIT ?
            """,
            *filters.args.toTypedArray(), limit,
        ) { row ->
            StockMovementResponse(
                id = row.uuid("id"),
                productId = row.uuid("product_id"),
                sku = row.string("sku"),
                movementType = row.string("movement_type"),
                quantityDelta = row.int("quantity_delta"),
                reference = row.string("reference"),
                occurredAtUtc = row.instant("occurred_at_utc"),
            )
        }
    }

    suspend fun purchaseOrders(paging: Paging): PagedList<PurchaseOrderResponse> {
        var totalCount = 0
        val orders = database.query(
            """
            SELECT t.total_count, o.*
            FROM (SELECT COUNT(*)::int AS total_count FROM inventory.purchase_orders) t
            LEFT JOIN (
                SELECT p.id, p.product_id, s.sku, s.product_name, p.supplier, p.ordered_quantity, p.received_quantity,
                       p.status, p.created_at_utc, p.updated_at_utc
                FROM inventory.purchase_orders p
                JOIN inventory.stock_items s ON s.product_id = p.product_id
                ORDER BY p.created_at_utc DESC, p.id DESC LIMIT ? OFFSET ?
            ) o ON true
            ORDER BY o.created_at_utc DESC, o.id DESC
            """,
            paging.pageSize, paging.offset,
        ) { row ->
            totalCount = row.int("total_count")
            row.uuidOrNull("id")?.let { id ->
                PurchaseOrderResponse(
                    id = id,
                    productId = row.uuid("product_id"),
                    sku = row.string("sku"),
                    productName = row.string("product_name"),
                    supplier = row.string("supplier"),
                    orderedQuantity = row.int("ordered_quantity"),
                    receivedQuantity = row.int("received_quantity"),
                    status = row.string("status"),
                    createdAtUtc = row.instant("created_at_utc"),
                    updatedAtUtc = row.instant("updated_at_utc"),
                )
            }
        }
        return PagedList(orders.filterNotNull(), paging, totalCount)
    }

    private fun toStockItem(row: Row): StockItemResponse {
        val onHand = row.int("quantity_on_hand")
        val reserved = row.int("quantity_reserved")
        val reorderThreshold = row.int("reorder_threshold")
        val isDiscontinued = row.boolean("is_discontinued")
        return StockItemResponse(
            id = row.uuid("id"),
            productId = row.uuid("product_id"),
            sku = row.string("sku"),
            productName = row.string("product_name"),
            quantityOnHand = onHand,
            quantityReserved = reserved,
            availableQuantity = onHand - reserved,
            reorderThreshold = reorderThreshold,
            isLowStock = onHand - reserved <= reorderThreshold && !isDiscontinued,
            isDiscontinued = isDiscontinued,
            updatedAtUtc = row.instant("updated_at_utc"),
        )
    }

    private companion object {
        const val STOCK_COLUMNS = """id, product_id, sku, product_name, quantity_on_hand, quantity_reserved,
               reorder_threshold, is_discontinued, updated_at_utc"""
        const val LOW_STOCK = "quantity_on_hand - quantity_reserved <= reorder_threshold AND NOT is_discontinued"
    }
}
