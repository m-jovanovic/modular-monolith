package io.modularmonolith.modules.shipments.database

import io.modularmonolith.common.database.Database
import io.modularmonolith.common.database.PagedList
import io.modularmonolith.common.database.Paging
import io.modularmonolith.common.database.Row
import io.modularmonolith.common.database.SqlFilters
import kotlinx.serialization.Serializable
import kotlin.time.Instant
import kotlin.uuid.Uuid

@Serializable
data class ShipmentItemResponse(
    val id: Uuid,
    val productId: Uuid,
    val sku: String,
    val productName: String,
    val quantity: Int,
)

/** A shipment as the API returns it, with its items in SKU order. */
@Serializable
data class ShipmentResponse(
    val id: Uuid,
    val shipmentNumber: String,
    val orderId: Uuid,
    val orderNumber: String,
    val recipientName: String,
    val shippingStreet: String,
    val shippingCity: String,
    val shippingCountry: String,
    val shippingPostalCode: String,
    val status: String,
    val carrier: String?,
    val trackingCode: String?,
    val createdAtUtc: Instant,
    val dispatchedAtUtc: Instant?,
    val deliveredAtUtc: Instant?,
    val items: List<ShipmentItemResponse>,
)

/** The read side. A `customerId` limits a query to what that customer bought; null means the shipments of everyone. */
class ShipmentsQueries(private val database: Database) {
    suspend fun shipment(id: Uuid, customerId: Uuid?): ShipmentResponse? {
        val filters = SqlFilters()
        filters.add("s.id = ?", id)
        if (customerId != null) filters.add("s.customer_id = ?", customerId)
        val reader = ShipmentReader()
        return database.query(
            "SELECT $COLUMNS FROM shipments.shipments s $ITEMS ${filters.where} ORDER BY i.sku",
            *filters.args.toTypedArray(), map = reader::read,
        ).firstOrNull()
    }

    /**
     * Reads the count, the page and its items in one statement: one round trip and one snapshot. A page past the end
     * still returns the count, in a row without a shipment.
     */
    suspend fun shipments(
        customerId: Uuid?, status: String?, search: String?, paging: Paging,
    ): PagedList<ShipmentResponse> = database.limitSearch(customerId == null && search != null) {
        page(customerId, status, search, paging)
    }

    private suspend fun page(
        customerId: Uuid?, status: String?, search: String?, paging: Paging,
    ): PagedList<ShipmentResponse> {
        val filters = SqlFilters()
        if (status != null) filters.add("status = ?", status)
        if (search != null) {
            filters.add("(order_number || ' ' || shipment_number || ' ' || recipient_name) COLLATE pg_c_utf8 ILIKE ?", "%$search%")
        }
        if (customerId != null) filters.add("customer_id = ?", customerId)
        val reader = ShipmentReader()
        var totalCount = 0
        val shipments = database.query(
            """
            SELECT t.total_count, $COLUMNS
            FROM (SELECT COUNT(*)::int AS total_count FROM shipments.shipments${filters.where}) t
            LEFT JOIN (
                SELECT * FROM shipments.shipments${filters.where}
                ORDER BY created_at_utc DESC, id DESC LIMIT ? OFFSET ?
            ) s ON true
            $ITEMS
            ORDER BY s.created_at_utc DESC, s.id DESC, i.sku
            """,
            *filters.args.toTypedArray(), *filters.args.toTypedArray(), paging.pageSize, paging.offset,
        ) { row ->
            totalCount = row.int("total_count")
            reader.read(row)
        }
        return PagedList(shipments.filterNotNull(), paging, totalCount)
    }

    /**
     * Joins the rows of one result, one row per item, into shipments. It returns each shipment at its first row; the
     * later rows add to the item list which that shipment already holds.
     */
    private class ShipmentReader {
        private val itemsByShipment = mutableMapOf<Uuid, MutableList<ShipmentItemResponse>>()

        fun read(row: Row): ShipmentResponse? {
            val id = row.uuidOrNull("id") ?: return null
            val known = itemsByShipment[id]
            val items = known ?: mutableListOf<ShipmentItemResponse>().also { itemsByShipment[id] = it }
            row.uuidOrNull("item_id")?.let { items += toItem(it, row) }
            return if (known == null) toShipment(id, row, items) else null
        }

        private fun toItem(id: Uuid, row: Row) = ShipmentItemResponse(
            id = id,
            productId = row.uuid("product_id"),
            sku = row.string("sku"),
            productName = row.string("product_name"),
            quantity = row.int("quantity"),
        )

        private fun toShipment(id: Uuid, row: Row, items: List<ShipmentItemResponse>) = ShipmentResponse(
            id = id,
            shipmentNumber = row.string("shipment_number"),
            orderId = row.uuid("order_id"),
            orderNumber = row.string("order_number"),
            recipientName = row.string("recipient_name"),
            shippingStreet = row.string("shipping_street"),
            shippingCity = row.string("shipping_city"),
            shippingCountry = row.string("shipping_country"),
            shippingPostalCode = row.string("shipping_postal_code"),
            status = row.string("status"),
            carrier = row.stringOrNull("carrier"),
            trackingCode = row.stringOrNull("tracking_code"),
            createdAtUtc = row.instant("created_at_utc"),
            dispatchedAtUtc = row.instantOrNull("dispatched_at_utc"),
            deliveredAtUtc = row.instantOrNull("delivered_at_utc"),
            items = items,
        )
    }

    private companion object {
        const val COLUMNS = """s.id, s.shipment_number, s.order_id, s.order_number, s.recipient_name,
               s.shipping_street, s.shipping_city, s.shipping_country, s.shipping_postal_code, s.status, s.carrier,
               s.tracking_code, s.created_at_utc, s.dispatched_at_utc, s.delivered_at_utc, i.id AS item_id,
               i.product_id, i.sku, i.product_name, i.quantity"""

        /**
         * LATERAL with its own ORDER BY keeps the planner to one index lookup per shipment. It could merge a plain
         * join, and a cached plan does not know how small the page is, so it may read the whole table.
         */
        const val ITEMS = """LEFT JOIN LATERAL (
                SELECT * FROM shipments.shipment_items WHERE shipment_id = s.id ORDER BY sku
            ) i ON true"""
    }
}
