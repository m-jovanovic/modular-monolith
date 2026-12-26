package io.modularmonolith.modules.shipments.database

import io.modularmonolith.common.database.Database
import io.modularmonolith.common.database.Row
import io.modularmonolith.common.outbox.Outbox
import io.modularmonolith.modules.shipments.domain.Destination
import io.modularmonolith.modules.shipments.domain.OrderCancellation
import io.modularmonolith.modules.shipments.domain.Shipment
import io.modularmonolith.modules.shipments.domain.ShipmentItem
import io.modularmonolith.modules.shipments.domain.ShipmentStatus
import kotlin.uuid.Uuid

/** Reads and writes the module's aggregates. Every write also saves the events the aggregate raised. */
class ShipmentsDb(private val database: Database, private val outbox: Outbox) {
    suspend fun <T> transaction(block: suspend () -> T): T = database.transaction(block)

    /**
     * Makes the creation and the cancellation of one order's shipment run one after the other, also while no shipment
     * row exists that could be locked. The key is the text every runtime uses.
     */
    suspend fun lockOrder(orderId: Uuid) = database.advisoryLock(orderId.toString())

    suspend fun isOrderCancelled(orderId: Uuid): Boolean =
        database.isTrue("SELECT EXISTS (SELECT 1 FROM shipments.cancelled_orders WHERE order_id = ?)", orderId)

    /** True when the order has a shipment already, or must not get one because it was cancelled. */
    suspend fun isOrderSettled(orderId: Uuid): Boolean = database.isTrue(
        """
        SELECT EXISTS (SELECT 1 FROM shipments.cancelled_orders WHERE order_id = ?)
            OR EXISTS (SELECT 1 FROM shipments.shipments WHERE order_id = ?)
        """,
        orderId, orderId,
    )

    /** Locks the row until the transaction ends, so two changes of one shipment run one after the other. */
    suspend fun lockShipment(id: Uuid): Shipment? =
        database.queryOne("SELECT $COLUMNS FROM shipments.shipments WHERE id = ? FOR UPDATE", id, map = ::toShipment)

    suspend fun lockShipmentOfOrder(orderId: Uuid): Shipment? = database.queryOne(
        "SELECT $COLUMNS FROM shipments.shipments WHERE order_id = ? FOR UPDATE", orderId, map = ::toShipment,
    )

    suspend fun insert(shipment: Shipment, items: List<ShipmentItem>) = with(shipment) {
        database.execute(
            """
            INSERT INTO shipments.shipments (id, shipment_number, order_id, customer_id, order_number, recipient_name,
                                             shipping_street, shipping_city, shipping_country, shipping_postal_code,
                                             status, created_at_utc, updated_at_utc)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            id, shipmentNumber, orderId, customerId, orderNumber, destination.recipientName, destination.street,
            destination.city, destination.country, destination.postalCode, status, createdAtUtc, updatedAtUtc,
        )
        database.executeBatch(
            """
            INSERT INTO shipments.shipment_items (id, shipment_id, product_id, sku, product_name, quantity)
            VALUES (?, ?, ?, ?, ?, ?)
            """,
            items.map { listOf(it.id, id, it.productId, it.sku, it.productName, it.quantity) },
        )
        outbox.saveEvents(this)
    }

    suspend fun update(shipment: Shipment) = with(shipment) {
        database.execute(
            """
            UPDATE shipments.shipments
            SET status = ?, carrier = ?, tracking_code = ?, updated_at_utc = ?, dispatched_at_utc = ?,
                delivered_at_utc = ?
            WHERE id = ?
            """,
            status, carrier, trackingCode, updatedAtUtc, dispatchedAtUtc, deliveredAtUtc, id,
        )
        outbox.saveEvents(this)
    }

    suspend fun insert(cancellation: OrderCancellation) {
        database.execute("INSERT INTO shipments.cancelled_orders (order_id) VALUES (?)", cancellation.orderId)
        outbox.saveEvents(cancellation)
    }

    private fun toShipment(row: Row) = Shipment(
        id = row.uuid("id"),
        shipmentNumber = row.string("shipment_number"),
        orderId = row.uuid("order_id"),
        customerId = row.uuidOrNull("customer_id"),
        orderNumber = row.string("order_number"),
        destination = Destination(
            recipientName = row.string("recipient_name"),
            street = row.string("shipping_street"),
            city = row.string("shipping_city"),
            country = row.string("shipping_country"),
            postalCode = row.string("shipping_postal_code"),
        ),
        status = ShipmentStatus.valueOf(row.string("status")),
        carrier = row.stringOrNull("carrier"),
        trackingCode = row.stringOrNull("tracking_code"),
        createdAtUtc = row.instant("created_at_utc"),
        updatedAtUtc = row.instant("updated_at_utc"),
        dispatchedAtUtc = row.instantOrNull("dispatched_at_utc"),
        deliveredAtUtc = row.instantOrNull("delivered_at_utc"),
    )

    private companion object {
        const val COLUMNS = """id, shipment_number, order_id, customer_id, order_number, recipient_name,
               shipping_street, shipping_city, shipping_country, shipping_postal_code, status, carrier, tracking_code,
               created_at_utc, updated_at_utc, dispatched_at_utc, delivered_at_utc"""
    }
}
