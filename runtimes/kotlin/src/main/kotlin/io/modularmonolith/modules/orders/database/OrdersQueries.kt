package io.modularmonolith.modules.orders.database

import io.modularmonolith.common.database.Database
import io.modularmonolith.common.database.PagedList
import io.modularmonolith.common.database.Paging
import io.modularmonolith.common.database.Row
import io.modularmonolith.common.database.SqlFilters
import io.modularmonolith.common.domain.Money
import kotlinx.serialization.Serializable
import kotlin.time.Instant
import kotlin.uuid.Uuid

@Serializable
data class OrderItemResponse(
    val id: Uuid,
    val productId: Uuid,
    val sku: String,
    val productName: String,
    val quantity: Int,
    val unitPrice: Money,
    val lineTotal: Money,
)

/** An order as the API returns it, with its items in SKU order. */
@Serializable
data class OrderResponse(
    val id: Uuid,
    val orderNumber: String,
    val customerId: Uuid,
    val customerName: String,
    val customerEmail: String,
    val shippingStreet: String,
    val shippingCity: String,
    val shippingCountry: String,
    val shippingPostalCode: String,
    val currency: String,
    val totalAmount: Money,
    val status: String,
    val carrier: String?,
    val trackingCode: String?,
    val rejectionReason: String?,
    val cancellationReason: String?,
    val createdAtUtc: Instant,
    val updatedAtUtc: Instant,
    val items: List<OrderItemResponse>,
)

/** Amounts in different currencies are never added together. */
@Serializable
data class OrdersOverviewResponse(
    val totalOrders: Int,
    val pendingStockCount: Int,
    val confirmedCount: Int,
    val shippedCount: Int,
    val deliveredCount: Int,
    val rejectedOrCancelledCount: Int,
    val confirmedRevenueByCurrency: List<CurrencyAmountResponse>,
)

@Serializable
data class CurrencyAmountResponse(val currency: String, val amount: Money)

/** The read side. A `customerId` limits a query to that customer's orders; null means the orders of everyone. */
class OrdersQueries(private val database: Database) {
    suspend fun order(id: Uuid, customerId: Uuid?): OrderResponse? {
        val filters = SqlFilters()
        filters.add("o.id = ?", id)
        if (customerId != null) filters.add("o.customer_id = ?", customerId)
        val reader = OrderReader()
        return database.query(
            "SELECT $COLUMNS FROM orders.orders o $ITEMS ${filters.where} ORDER BY i.sku",
            *filters.args.toTypedArray(), map = reader::read,
        ).firstOrNull()
    }

    /**
     * Reads the count, the page and its items in one statement: one round trip and one snapshot. A page past the end
     * still returns the count, in a row without an order.
     */
    suspend fun orders(
        customerId: Uuid?, status: String?, search: String?, paging: Paging,
    ): PagedList<OrderResponse> = database.limitSearch(customerId == null && search != null) {
        page(customerId, status, search, paging)
    }

    private suspend fun page(
        customerId: Uuid?, status: String?, search: String?, paging: Paging,
    ): PagedList<OrderResponse> {
        val filters = SqlFilters()
        if (customerId != null) filters.add("customer_id = ?", customerId)
        if (status != null) filters.add("status = ?", status)
        if (search != null) {
            filters.add("(order_number || ' ' || customer_name || ' ' || customer_email) COLLATE pg_c_utf8 ILIKE ?", "%$search%")
        }
        val reader = OrderReader()
        var totalCount = 0
        val orders = database.query(
            """
            SELECT t.total_count, $COLUMNS
            FROM (SELECT COUNT(*)::int AS total_count FROM orders.orders${filters.where}) t
            LEFT JOIN (
                SELECT * FROM orders.orders${filters.where} ORDER BY created_at_utc DESC, id DESC LIMIT ? OFFSET ?
            ) o ON true
            $ITEMS
            ORDER BY o.created_at_utc DESC, o.id DESC, i.sku
            """,
            *filters.args.toTypedArray(), *filters.args.toTypedArray(), paging.pageSize, paging.offset,
        ) { row ->
            totalCount = row.int("total_count")
            reader.read(row)
        }
        return PagedList(orders.filterNotNull(), paging, totalCount)
    }

    /** One row per currency, so the counts and the revenue come out of one pass over the orders. */
    suspend fun overview(customerId: Uuid?): OrdersOverviewResponse {
        val filters = SqlFilters()
        if (customerId != null) filters.add("customer_id = ?", customerId)
        val currencies = database.query(
            """
            SELECT currency,
                   COUNT(*)::int AS total,
                   COUNT(*) FILTER (WHERE status = 'PendingStock')::int AS pending_stock,
                   COUNT(*) FILTER (WHERE status = 'Confirmed')::int AS confirmed,
                   COUNT(*) FILTER (WHERE status = 'Shipped')::int AS shipped,
                   COUNT(*) FILTER (WHERE status = 'Delivered')::int AS delivered,
                   COUNT(*) FILTER (
                       WHERE status IN ('StockRejected', 'CancellationPending', 'Cancelled'))::int AS ended,
                   COALESCE(SUM(total_amount) FILTER (
                       WHERE status IN ('Confirmed', 'Shipped', 'Delivered')), 0) AS revenue
            FROM orders.orders${filters.where} GROUP BY currency ORDER BY currency
            """,
            *filters.args.toTypedArray(),
        ) { row ->
            CurrencyRow(
                currency = row.string("currency"),
                total = row.int("total"),
                pendingStock = row.int("pending_stock"),
                confirmed = row.int("confirmed"),
                shipped = row.int("shipped"),
                delivered = row.int("delivered"),
                ended = row.int("ended"),
                revenue = row.money("revenue"),
            )
        }
        return OrdersOverviewResponse(
            totalOrders = currencies.sumOf { it.total },
            pendingStockCount = currencies.sumOf { it.pendingStock },
            confirmedCount = currencies.sumOf { it.confirmed },
            shippedCount = currencies.sumOf { it.shipped },
            deliveredCount = currencies.sumOf { it.delivered },
            rejectedOrCancelledCount = currencies.sumOf { it.ended },
            confirmedRevenueByCurrency = currencies
                .filter { it.confirmed + it.shipped + it.delivered > 0 }
                .map { CurrencyAmountResponse(it.currency, it.revenue) },
        )
    }

    private class CurrencyRow(
        val currency: String,
        val total: Int,
        val pendingStock: Int,
        val confirmed: Int,
        val shipped: Int,
        val delivered: Int,
        val ended: Int,
        val revenue: Money,
    )

    /**
     * Joins the rows of one result, one row per item, into orders. It returns each order at its first row; the later
     * rows add to the item list which that order already holds.
     */
    private class OrderReader {
        private val itemsByOrder = mutableMapOf<Uuid, MutableList<OrderItemResponse>>()

        fun read(row: Row): OrderResponse? {
            val id = row.uuidOrNull("id") ?: return null
            val known = itemsByOrder[id]
            val items = known ?: mutableListOf<OrderItemResponse>().also { itemsByOrder[id] = it }
            row.uuidOrNull("item_id")?.let { items += toItem(it, row) }
            return if (known == null) toOrder(id, row, items) else null
        }

        private fun toItem(id: Uuid, row: Row) = OrderItemResponse(
            id = id,
            productId = row.uuid("product_id"),
            sku = row.string("sku"),
            productName = row.string("product_name"),
            quantity = row.int("quantity"),
            unitPrice = row.money("unit_price"),
            lineTotal = row.money("line_total"),
        )

        private fun toOrder(id: Uuid, row: Row, items: List<OrderItemResponse>) = OrderResponse(
            id = id,
            orderNumber = row.string("order_number"),
            customerId = row.uuid("customer_id"),
            customerName = row.string("customer_name"),
            customerEmail = row.string("customer_email"),
            shippingStreet = row.string("shipping_street"),
            shippingCity = row.string("shipping_city"),
            shippingCountry = row.string("shipping_country"),
            shippingPostalCode = row.string("shipping_postal_code"),
            currency = row.string("currency"),
            totalAmount = row.money("total_amount"),
            status = row.string("status"),
            carrier = row.stringOrNull("carrier"),
            trackingCode = row.stringOrNull("tracking_code"),
            rejectionReason = row.stringOrNull("rejection_reason"),
            cancellationReason = row.stringOrNull("cancellation_reason"),
            createdAtUtc = row.instant("created_at_utc"),
            updatedAtUtc = row.instant("updated_at_utc"),
            items = items,
        )
    }

    private companion object {
        const val COLUMNS = """o.id, o.order_number, o.customer_id, o.customer_name, o.customer_email,
               o.shipping_street, o.shipping_city, o.shipping_country, o.shipping_postal_code, o.currency,
               o.total_amount, o.status, o.carrier, o.tracking_code, o.rejection_reason, o.cancellation_reason,
               o.created_at_utc, o.updated_at_utc, i.id AS item_id, i.product_id, i.sku, i.product_name, i.quantity,
               i.unit_price, i.line_total"""

        /**
         * LATERAL with its own ORDER BY keeps the planner to one index lookup per order. It could merge a plain join,
         * and a cached plan does not know how small the page is, so it may read the whole table.
         */
        const val ITEMS = """LEFT JOIN LATERAL (
                SELECT * FROM orders.order_items WHERE order_id = o.id ORDER BY sku
            ) i ON true"""
    }
}
