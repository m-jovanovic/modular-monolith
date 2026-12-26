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

@Serializable
data class InventoryOverviewResponse(
    val quantityOnHand: Long,
    val quantityReserved: Long,
    val availableQuantity: Long,
    val outstandingPurchaseOrderCount: Long?,
    val quantityOnOrder: Long?,
)

/** The read side: queries that return what the API responds with, without loading aggregates. */
class InventoryQueries(private val database: Database) {
    suspend fun overview(includePurchaseOrders: Boolean): InventoryOverviewResponse = database.query(
        """
        SELECT s.on_hand, s.reserved, p.outstanding, p.on_order
        FROM (
            SELECT COALESCE(SUM(quantity_on_hand), 0) AS on_hand, COALESCE(SUM(quantity_reserved), 0) AS reserved
            FROM inventory.stock_items
        ) s
        LEFT JOIN (
            SELECT COUNT(*) AS outstanding, COALESCE(SUM(ordered_quantity - received_quantity), 0) AS on_order
            FROM inventory.purchase_orders WHERE status IN ('Open', 'PartiallyReceived')
        ) p ON ?
        """,
        includePurchaseOrders,
    ) { row ->
        val onHand = row.long("on_hand")
        val reserved = row.long("reserved")
        InventoryOverviewResponse(
            quantityOnHand = onHand,
            quantityReserved = reserved,
            availableQuantity = onHand - reserved,
            outstandingPurchaseOrderCount = row.longOrNull("outstanding"),
            quantityOnOrder = row.longOrNull("on_order"),
        )
    }.single()

    suspend fun stockItem(productId: Uuid): StockItemResponse? = database.queryOne(
        "SELECT $STOCK_COLUMNS FROM inventory.stock_items WHERE product_id = ?", productId, map = ::toStockItem,
    )

    /**
     * Reads the count and the page in one statement, so both come from one snapshot. A page past the end still
     * returns the count, in a row without an item.
     */
    suspend fun stockItems(
        lowStockOnly: Boolean, status: String?, search: String?, lowStockFirst: Boolean, paging: Paging,
    ): PagedList<StockItemResponse> {
        val filters = SqlFilters()
        if (lowStockOnly) filters.add(LOW_STOCK)
        if (status != null) filters.add("$STOCK_STATUS = ?", status)
        if (search != null) filters.add("(sku || ' ' || product_name) COLLATE pg_c_utf8 ILIKE ?", "%$search%")
        val where = filters.where
        val orderBy = if (lowStockFirst) "($LOW_STOCK) DESC, product_name, sku" else "sku"
        var totalCount = 0
        val items = database.query(
            """
            SELECT t.total_count, s.*
            FROM (SELECT COUNT(*)::int AS total_count FROM inventory.stock_items$where) t
            LEFT JOIN (
                SELECT $STOCK_COLUMNS FROM inventory.stock_items$where ORDER BY $orderBy LIMIT ? OFFSET ?
            ) s ON true
            ORDER BY $orderBy
            """,
            *filters.args.toTypedArray(), *filters.args.toTypedArray(), paging.pageSize, paging.offset,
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

    suspend fun purchaseOrders(status: String?, search: String?, paging: Paging): PagedList<PurchaseOrderResponse> {
        val filters = SqlFilters()
        if (status == "Outstanding") {
            filters.add("p.status IN ('Open', 'PartiallyReceived')")
        } else if (status != null) {
            filters.add("p.status = ?", status)
        }
        if (search != null) {
            filters.add(
                "(s.sku || ' ' || p.supplier || ' ' || s.product_name || ' PO-' || left(p.id::text, 8) || '-' || right(p.id::text, 8)) " +
                    "COLLATE pg_c_utf8 ILIKE ?",
                "%$search%",
            )
        }
        val countJoin = if (search == null) "" else JOIN_STOCK
        val where = filters.where
        var totalCount = 0
        val orders = database.query(
            """
            SELECT t.total_count, o.*
            FROM (SELECT COUNT(*)::int AS total_count FROM inventory.purchase_orders p $countJoin$where) t
            LEFT JOIN (
                SELECT p.id, p.product_id, s.sku, s.product_name, p.supplier, p.ordered_quantity, p.received_quantity,
                       p.status, p.created_at_utc, p.updated_at_utc
                FROM inventory.purchase_orders p
                $JOIN_STOCK$where
                ORDER BY p.created_at_utc DESC, p.id DESC LIMIT ? OFFSET ?
            ) o ON true
            ORDER BY o.created_at_utc DESC, o.id DESC
            """,
            *filters.args.toTypedArray(), *filters.args.toTypedArray(), paging.pageSize, paging.offset,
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
        const val JOIN_STOCK = "JOIN inventory.stock_items s ON s.product_id = p.product_id"
        const val STOCK_STATUS = """(CASE WHEN is_discontinued THEN 'Discontinued'
               WHEN quantity_on_hand = quantity_reserved THEN 'OutOfStock'
               WHEN quantity_on_hand - quantity_reserved <= reorder_threshold THEN 'LowStock' ELSE 'InStock' END)"""
        const val LOW_STOCK = "quantity_on_hand - quantity_reserved <= reorder_threshold AND NOT is_discontinued"
    }
}
