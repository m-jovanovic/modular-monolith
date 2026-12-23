package io.modularmonolith.modules.orders.database

import io.modularmonolith.common.database.Database
import io.modularmonolith.common.database.Row
import io.modularmonolith.common.database.SqlFilters
import io.modularmonolith.common.outbox.Outbox
import io.modularmonolith.modules.orders.domain.Customer
import io.modularmonolith.modules.orders.domain.Order
import io.modularmonolith.modules.orders.domain.OrderStatus
import io.modularmonolith.modules.orders.domain.ShippingAddress
import kotlin.uuid.Uuid

/** Reads and writes the module's aggregates. Every write also saves the events the aggregate raised. */
class OrdersDb(private val database: Database, private val outbox: Outbox) {
    suspend fun <T> transaction(block: suspend () -> T): T = database.transaction(block)

    suspend fun customer(id: Uuid): Customer? = database.queryOne(
        """
        SELECT id, email, first_name, last_name, created_at_utc, profile_updated_at_utc
        FROM orders.customers WHERE id = ?
        """,
        id,
    ) { row ->
        Customer.fromProfile(
            id = row.uuid("id"),
            email = row.string("email"),
            firstName = row.string("first_name"),
            lastName = row.string("last_name"),
            createdAtUtc = row.instant("created_at_utc"),
            profileUpdatedAtUtc = row.instantOrNull("profile_updated_at_utc"),
        )
    }

    /** Writes a fallback customer, unless a Users event or another order wrote the customer first. */
    suspend fun insertIfMissing(customer: Customer) = with(customer) {
        database.execute(
            """
            INSERT INTO orders.customers (id, email, first_name, last_name, created_at_utc)
            VALUES (?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING
            """,
            id, email, firstName, lastName, createdAtUtc,
        )
    }

    /** Keeps the profile of the newest event, whatever the order in which the events are handled. */
    suspend fun upsertProfile(customer: Customer) = with(customer) {
        database.execute(
            """
            INSERT INTO orders.customers AS c (id, email, first_name, last_name, created_at_utc, profile_updated_at_utc)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT (id) DO UPDATE
            SET email = EXCLUDED.email, first_name = EXCLUDED.first_name, last_name = EXCLUDED.last_name,
                profile_updated_at_utc = EXCLUDED.profile_updated_at_utc
            WHERE c.profile_updated_at_utc IS NULL OR c.profile_updated_at_utc <= EXCLUDED.profile_updated_at_utc
            """,
            id, email, firstName, lastName, createdAtUtc, profileUpdatedAtUtc,
        )
    }

    suspend fun orderIdByIdempotencyKey(customerId: Uuid, key: String): Uuid? = database.queryOne(
        "SELECT id FROM orders.orders WHERE customer_id = ? AND idempotency_key = ?", customerId, key,
    ) { it.uuid("id") }

    /**
     * Locks the row until the transaction ends, so a cancellation and an event about one order run one after the
     * other. With a [customerId], an order of someone else is not found.
     */
    suspend fun lockOrder(id: Uuid, customerId: Uuid? = null): Order? {
        val filters = SqlFilters()
        filters.add("id = ?", id)
        if (customerId != null) filters.add("customer_id = ?", customerId)
        return database.queryOne(
            """
            SELECT id, order_number, customer_id, customer_name, customer_email, shipping_street, shipping_city,
                   shipping_country, shipping_postal_code, currency, total_amount, status, carrier, tracking_code,
                   rejection_reason, cancellation_reason, idempotency_key, fulfilment_started_at_utc,
                   created_at_utc, updated_at_utc
            FROM orders.orders${filters.where} FOR UPDATE
            """,
            *filters.args.toTypedArray(), map = ::toOrder,
        )
    }

    suspend fun insert(placed: Order.Placed) = with(placed.order) {
        database.execute(
            """
            INSERT INTO orders.orders (id, order_number, customer_id, customer_name, customer_email, shipping_street,
                                       shipping_city, shipping_country, shipping_postal_code, currency, total_amount,
                                       status, idempotency_key, created_at_utc, updated_at_utc)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            id, orderNumber, customerId, customerName, customerEmail, address.street, address.city, address.country,
            address.postalCode, currency, totalAmount, status, idempotencyKey, createdAtUtc, updatedAtUtc,
        )
        database.executeBatch(
            """
            INSERT INTO orders.order_items (id, order_id, product_id, sku, product_name, quantity, unit_price, line_total)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """,
            placed.items.map { item ->
                with(item.line) {
                    listOf(item.id, placed.order.id, productId, sku, productName, quantity, unitPrice, item.lineTotal)
                }
            },
        )
        outbox.saveEvents(this)
    }

    suspend fun update(order: Order) = with(order) {
        database.execute(
            """
            UPDATE orders.orders
            SET status = ?, carrier = ?, tracking_code = ?, rejection_reason = ?, cancellation_reason = ?,
                fulfilment_started_at_utc = ?, updated_at_utc = ?
            WHERE id = ?
            """,
            status, carrier, trackingCode, rejectionReason, cancellationReason, fulfilmentStartedAtUtc, updatedAtUtc, id,
        )
        outbox.saveEvents(this)
    }

    private fun toOrder(row: Row) = Order(
        id = row.uuid("id"),
        orderNumber = row.string("order_number"),
        customerId = row.uuid("customer_id"),
        customerName = row.string("customer_name"),
        customerEmail = row.string("customer_email"),
        address = ShippingAddress(
            street = row.string("shipping_street"),
            city = row.string("shipping_city"),
            country = row.string("shipping_country"),
            postalCode = row.string("shipping_postal_code"),
        ),
        currency = row.string("currency"),
        totalAmount = row.money("total_amount"),
        status = OrderStatus.valueOf(row.string("status")),
        carrier = row.stringOrNull("carrier"),
        trackingCode = row.stringOrNull("tracking_code"),
        rejectionReason = row.stringOrNull("rejection_reason"),
        cancellationReason = row.stringOrNull("cancellation_reason"),
        idempotencyKey = row.stringOrNull("idempotency_key"),
        fulfilmentStartedAtUtc = row.instantOrNull("fulfilment_started_at_utc"),
        createdAtUtc = row.instant("created_at_utc"),
        updatedAtUtc = row.instant("updated_at_utc"),
    )

    companion object {
        const val IDEMPOTENCY_KEY_INDEX = "ix_orders_customer_id_idempotency_key"
    }
}
