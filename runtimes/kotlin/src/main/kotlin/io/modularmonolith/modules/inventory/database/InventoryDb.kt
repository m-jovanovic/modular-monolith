package io.modularmonolith.modules.inventory.database

import io.modularmonolith.common.database.Database
import io.modularmonolith.common.database.Row
import io.modularmonolith.common.database.uuidArray
import io.modularmonolith.common.outbox.Outbox
import io.modularmonolith.modules.inventory.domain.PurchaseOrder
import io.modularmonolith.modules.inventory.domain.PurchaseOrderStatus
import io.modularmonolith.modules.inventory.domain.ReservationStatus
import io.modularmonolith.modules.inventory.domain.ReservedLineSnapshot
import io.modularmonolith.modules.inventory.domain.ShippingAddress
import io.modularmonolith.modules.inventory.domain.StockItem
import io.modularmonolith.modules.inventory.domain.StockMovement
import io.modularmonolith.modules.inventory.domain.StockReservation
import io.modularmonolith.common.domain.newId
import kotlin.uuid.Uuid

/** Reads and writes the module's aggregates. Every write also saves the events the aggregate raised. */
class InventoryDb(private val database: Database, private val outbox: Outbox) {
    suspend fun <T> transaction(block: suspend () -> T): T = database.transaction(block)

    /**
     * Serialises what one product or order can be hit with: the text is the bare id, so every runtime takes the same
     * lock. A row lock cannot do this, because the row may not exist yet.
     */
    suspend fun lockId(id: Uuid) = database.advisoryLock(id.toString())

    // ---- Stock items

    /**
     * Locks the items of [productIds] until the transaction ends, always in product order, so two orders that share
     * products wait for each other instead of deadlocking. A product without an item is absent from the result.
     */
    suspend fun lockStockItems(productIds: Collection<Uuid>): Map<Uuid, StockItem> = database.query(
        """
        SELECT id, product_id, sku, product_name, quantity_on_hand, quantity_reserved, reorder_threshold,
               is_discontinued, updated_at_utc
        FROM inventory.stock_items WHERE product_id = ANY(?) ORDER BY product_id FOR UPDATE
        """,
        uuidArray(productIds.distinct()), map = ::toStockItem,
    ).associateBy { it.productId }

    suspend fun lockStockItem(productId: Uuid): StockItem? = lockStockItems(listOf(productId))[productId]

    suspend fun stockItemExists(productId: Uuid): Boolean =
        database.isTrue("SELECT EXISTS (SELECT 1 FROM inventory.stock_items WHERE product_id = ?)", productId)

    suspend fun insert(item: StockItem) = with(item) {
        database.execute(
            """
            INSERT INTO inventory.stock_items (id, product_id, sku, product_name, quantity_on_hand, quantity_reserved,
                                               reorder_threshold, is_discontinued, updated_at_utc)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            id, productId, sku, productName, quantityOnHand, quantityReserved, reorderThreshold, isDiscontinued,
            updatedAtUtc,
        )
        outbox.saveEvents(this)
    }

    /** Writes changed items and their ledger entries in two batches, however many lines an order has. */
    suspend fun save(items: Collection<StockItem>, movements: List<StockMovement> = emptyList()) {
        database.executeBatch(
            """
            UPDATE inventory.stock_items
            SET quantity_on_hand = ?, quantity_reserved = ?, reorder_threshold = ?, is_discontinued = ?,
                updated_at_utc = ?
            WHERE id = ?
            """,
            items.map {
                listOf(
                    it.quantityOnHand, it.quantityReserved, it.reorderThreshold, it.isDiscontinued, it.updatedAtUtc,
                    it.id,
                )
            },
        )
        insertMovements(movements)
        outbox.saveEvents(*items.toTypedArray())
    }

    suspend fun insertMovements(movements: List<StockMovement>) = database.executeBatch(
        """
        INSERT INTO inventory.stock_movements (id, stock_item_id, product_id, sku, movement_type, quantity_delta,
                                               reference, occurred_at_utc)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        """,
        movements.map {
            listOf(
                it.id, it.stockItemId, it.productId, it.sku, it.movementType, it.quantityDelta, it.reference,
                it.occurredAtUtc,
            )
        },
    )

    // ---- Discontinued products

    suspend fun recordDiscontinued(productId: Uuid) {
        database.execute(
            "INSERT INTO inventory.discontinued_products (product_id) VALUES (?) ON CONFLICT (product_id) DO NOTHING",
            productId,
        )
    }

    suspend fun wasDiscontinued(productId: Uuid): Boolean = database.isTrue(
        "SELECT EXISTS (SELECT 1 FROM inventory.discontinued_products WHERE product_id = ?)", productId,
    )

    // ---- Reservations

    suspend fun recordCancellation(orderId: Uuid) {
        database.execute(
            "INSERT INTO inventory.cancelled_orders (order_id) VALUES (?) ON CONFLICT (order_id) DO NOTHING",
            orderId,
        )
    }

    suspend fun wasCancelledOrReserved(orderId: Uuid): Boolean = database.isTrue(
        """
        SELECT EXISTS (SELECT 1 FROM inventory.cancelled_orders WHERE order_id = ?)
            OR EXISTS (SELECT 1 FROM inventory.stock_reservations WHERE order_id = ?)
        """,
        orderId, orderId,
    )

    /** The order's reservation with its lines. Take [lockId] of the order first. */
    suspend fun reservation(orderId: Uuid): StockReservation? {
        val lines = database.query(
            """
            SELECT l.product_id, l.sku, l.product_name, l.quantity
            FROM inventory.stock_reservation_lines l
            JOIN inventory.stock_reservations r ON r.id = l.stock_reservation_id
            WHERE r.order_id = ?
            """,
            orderId,
        ) {
            ReservedLineSnapshot(it.uuid("product_id"), it.string("sku"), it.string("product_name"), it.int("quantity"))
        }
        return database.queryOne(
            """
            SELECT id, order_id, order_number, recipient_name, shipping_street, shipping_city, shipping_country,
                   shipping_postal_code, status, rejection_reason, created_at_utc, updated_at_utc
            FROM inventory.stock_reservations WHERE order_id = ?
            """,
            orderId,
        ) { toReservation(it, lines) }
    }

    suspend fun insert(reservation: StockReservation) = with(reservation) {
        database.execute(
            """
            INSERT INTO inventory.stock_reservations (id, order_id, order_number, recipient_name, shipping_street,
                shipping_city, shipping_country, shipping_postal_code, status, rejection_reason, created_at_utc,
                updated_at_utc)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            id, orderId, orderNumber, recipientName, address.street, address.city, address.country,
            address.postalCode, status, rejectionReason, createdAtUtc, updatedAtUtc,
        )
        database.executeBatch(
            """
            INSERT INTO inventory.stock_reservation_lines (id, stock_reservation_id, product_id, sku, product_name,
                                                           quantity)
            VALUES (?, ?, ?, ?, ?, ?)
            """,
            lines.map { listOf(newId(), id, it.productId, it.sku, it.productName, it.quantity) },
        )
        outbox.saveEvents(this)
    }

    suspend fun update(reservation: StockReservation) = with(reservation) {
        database.execute(
            "UPDATE inventory.stock_reservations SET status = ?, updated_at_utc = ? WHERE id = ?",
            status, updatedAtUtc, id,
        )
        outbox.saveEvents(this)
    }

    // ---- Purchase orders

    /** Locks the order, so receipts and a cancellation of it run one after the other. */
    suspend fun lockPurchaseOrder(id: Uuid): PurchaseOrder? = database.queryOne(
        """
        SELECT id, product_id, supplier, ordered_quantity, received_quantity, status, created_at_utc, updated_at_utc
        FROM inventory.purchase_orders WHERE id = ? FOR UPDATE
        """,
        id, map = ::toPurchaseOrder,
    )

    suspend fun insert(order: PurchaseOrder) = with(order) {
        database.execute(
            """
            INSERT INTO inventory.purchase_orders (id, product_id, supplier, ordered_quantity, received_quantity,
                                                   status, created_at_utc, updated_at_utc)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """,
            id, productId, supplier, orderedQuantity, receivedQuantity, status, createdAtUtc, updatedAtUtc,
        )
        outbox.saveEvents(this)
    }

    suspend fun update(order: PurchaseOrder) = with(order) {
        database.execute(
            """
            UPDATE inventory.purchase_orders SET received_quantity = ?, status = ?, updated_at_utc = ?
            WHERE id = ?
            """,
            receivedQuantity, status, updatedAtUtc, id,
        )
        outbox.saveEvents(this)
    }

    /** The quantity already received under this delivery reference, or null. */
    suspend fun receiptQuantity(orderId: Uuid, reference: String): Int? = database.queryOne(
        """
        SELECT quantity FROM inventory.purchase_order_receipts
        WHERE purchase_order_id = ? AND receipt_reference = ?
        """,
        orderId, reference,
    ) { it.int("quantity") }

    suspend fun insertReceipt(orderId: Uuid, reference: String, quantity: Int) {
        database.execute(
            """
            INSERT INTO inventory.purchase_order_receipts (purchase_order_id, receipt_reference, quantity)
            VALUES (?, ?, ?)
            """,
            orderId, reference, quantity,
        )
    }

    private fun toStockItem(row: Row) = StockItem(
        id = row.uuid("id"),
        productId = row.uuid("product_id"),
        sku = row.string("sku"),
        productName = row.string("product_name"),
        quantityOnHand = row.int("quantity_on_hand"),
        quantityReserved = row.int("quantity_reserved"),
        reorderThreshold = row.int("reorder_threshold"),
        isDiscontinued = row.boolean("is_discontinued"),
        updatedAtUtc = row.instant("updated_at_utc"),
    )

    private fun toReservation(row: Row, lines: List<ReservedLineSnapshot>) = StockReservation(
        id = row.uuid("id"),
        orderId = row.uuid("order_id"),
        orderNumber = row.string("order_number"),
        recipientName = row.string("recipient_name"),
        address = ShippingAddress(
            row.string("shipping_street"), row.string("shipping_city"), row.string("shipping_country"),
            row.string("shipping_postal_code"),
        ),
        status = ReservationStatus.valueOf(row.string("status")),
        rejectionReason = row.stringOrNull("rejection_reason"),
        lines = lines,
        createdAtUtc = row.instant("created_at_utc"),
        updatedAtUtc = row.instant("updated_at_utc"),
    )

    private fun toPurchaseOrder(row: Row) = PurchaseOrder(
        id = row.uuid("id"),
        productId = row.uuid("product_id"),
        supplier = row.string("supplier"),
        orderedQuantity = row.int("ordered_quantity"),
        receivedQuantity = row.int("received_quantity"),
        status = PurchaseOrderStatus.valueOf(row.string("status")),
        createdAtUtc = row.instant("created_at_utc"),
        updatedAtUtc = row.instant("updated_at_utc"),
    )
}
