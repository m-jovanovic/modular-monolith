package io.modularmonolith.modules.orders.database;

import io.modularmonolith.common.SqlFilters;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.outbox.ModuleOutboxSupport;
import io.modularmonolith.modules.orders.domain.customers.Customer;
import io.modularmonolith.modules.orders.domain.orders.Order;
import io.modularmonolith.modules.orders.domain.orders.OrderStatus;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** The orders module's database: its transaction boundary, aggregate persistence and outbox writes. */
public final class OrdersDb {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactionTemplate;
    private final ModuleOutboxSupport outbox;

    public OrdersDb(JdbcTemplate jdbc, TransactionTemplate transactionTemplate, ModuleOutboxSupport outbox) {
        this.jdbc = jdbc;
        this.transactionTemplate = transactionTemplate;
        this.outbox = outbox;
    }

    public <T> T inTransaction(Supplier<T> action) {
        return transactionTemplate.execute(status -> action.get());
    }

    // ---- Customer ----

    public Optional<Customer> getCustomerById(UUID id) {
        List<Customer> rows = jdbc.query(
                "SELECT id, email, first_name, last_name, created_at_utc FROM orders.customers WHERE id = ?",
                (rs, n) -> Customer.create(
                        rs.getObject("id", UUID.class),
                        rs.getString("email"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getTimestamp("created_at_utc").toInstant()),
                id);
        return rows.stream().findFirst();
    }
    /** A customer and the order they already placed with an idempotency key; either can be missing. */
    public record CustomerAndReplayedOrder(Optional<Customer> customer, Optional<UUID> replayedOrderId) {
    }

    /**
     * The customer, and the order they already placed with {@code idempotencyKey} when the request carries one.
     * Both in one statement: one pooled connection and one round trip.
     */
    public CustomerAndReplayedOrder getCustomerAndReplayedOrder(UUID customerId, String idempotencyKey) {
        List<CustomerAndReplayedOrder> rows = jdbc.query(
                """
                SELECT c.id, c.email, c.first_name, c.last_name, c.created_at_utc,
                       (SELECT o.id FROM orders.orders o
                        WHERE o.customer_id = ? AND o.idempotency_key = ?) AS replayed_order_id
                FROM (SELECT CAST(? AS uuid) AS id) AS requested
                LEFT JOIN orders.customers c ON c.id = requested.id
                """,
                (rs, n) -> {
                    UUID id = rs.getObject("id", UUID.class);
                    Optional<Customer> customer = id == null
                            ? Optional.empty()
                            : Optional.of(Customer.create(
                                    id,
                                    rs.getString("email"),
                                    rs.getString("first_name"),
                                    rs.getString("last_name"),
                                    rs.getTimestamp("created_at_utc").toInstant()));
                    return new CustomerAndReplayedOrder(
                            customer, Optional.ofNullable(rs.getObject("replayed_order_id", UUID.class)));
                },
                customerId, idempotencyKey, customerId);
        return rows.get(0);
    }
    public void insert(Customer c) {
        jdbc.update(
                "INSERT INTO orders.customers (id, email, first_name, last_name, created_at_utc) VALUES (?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING",
                c.id(), c.email(), c.firstName(), c.lastName(), Timestamp.from(c.createdAtUtc()));
    }

    /**
     * Writes the profile a Users event carries unless the row already holds a newer one, so events handled out of
     * order leave the newest profile. The row order placement inserts has no profile time and is always replaced.
     */
    public void upsertProfile(Customer c, Instant profileUpdatedAtUtc) {
        jdbc.update("""
                INSERT INTO orders.customers AS c (id, email, first_name, last_name, created_at_utc, profile_updated_at_utc)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (id) DO UPDATE
                SET email = EXCLUDED.email, first_name = EXCLUDED.first_name, last_name = EXCLUDED.last_name,
                    profile_updated_at_utc = EXCLUDED.profile_updated_at_utc
                WHERE c.profile_updated_at_utc IS NULL OR c.profile_updated_at_utc <= EXCLUDED.profile_updated_at_utc
                """,
                c.id(), c.email(), c.firstName(), c.lastName(), Timestamp.from(c.createdAtUtc()),
                Timestamp.from(profileUpdatedAtUtc));
    }

    // ---- Order ----

    /** The unique index on (customer_id, idempotency_key). */
    public static final String IDEMPOTENCY_KEY_INDEX = "ix_orders_customer_id_idempotency_key";

    /** True when the failure is the unique violation of (customer_id, idempotency_key). */
    public static boolean isIdempotencyKeyConflict(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && "23505".equals(sql.getSQLState())
                    && String.valueOf(sql.getMessage()).contains(IDEMPOTENCY_KEY_INDEX)) {
                return true;
            }
        }
        return false;
    }

    /** The order this customer already placed with {@code key}, if any. */
    public Optional<UUID> findOrderIdByIdempotencyKey(UUID customerId, String key) {
        return jdbc.query(
                "SELECT id FROM orders.orders WHERE customer_id = ? AND idempotency_key = ?",
                (rs, n) -> rs.getObject("id", UUID.class),
                customerId, key).stream().findFirst();
    }

    private static Instant instantOrNull(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }


    /** Applies a saga step to the order under its row lock; an order that does not exist is ignored. */
    public Result<Void> applySagaChange(UUID orderId, Consumer<Order> change) {
        return inTransaction(() -> {
            getOrderForUpdate(orderId).ifPresent(order -> {
                change.accept(order);
                update(order);
            });
            return Result.success();
        });
    }

    /**
     * Locks the order row for a status change. The order's lines are not loaded: no transition reads them, and
     * they are only written when the order is placed.
     */
    public Optional<Order> getOrderForUpdate(UUID id) {
        return getOrderForUpdate(id, null);
    }

    public Optional<Order> getOrderForUpdate(UUID id, UUID customerId) {
        SqlFilters filters = new SqlFilters().and("id = ?", id);
        if (customerId != null) {
            filters.and("customer_id = ?", customerId);
        }
        return jdbc.query(
                "SELECT id, order_number, customer_id, customer_name, customer_email, shipping_street, shipping_city, shipping_country, shipping_postal_code, currency, total_amount, status, carrier, tracking_code, rejection_reason, cancellation_reason, idempotency_key, fulfilment_started_at_utc, created_at_utc, updated_at_utc "
                        + "FROM orders.orders" + filters.where() + " FOR UPDATE",
                (rs, n) -> Order.rehydrate(
                        rs.getObject("id", UUID.class),
                        rs.getString("order_number"),
                        rs.getObject("customer_id", UUID.class),
                        rs.getString("customer_name"),
                        rs.getString("customer_email"),
                        rs.getString("shipping_street"),
                        rs.getString("shipping_city"),
                        rs.getString("shipping_country"),
                        rs.getString("shipping_postal_code"),
                        rs.getString("currency"),
                        rs.getBigDecimal("total_amount"),
                        OrderStatus.valueOf(rs.getString("status")),
                        rs.getString("carrier"),
                        rs.getString("tracking_code"),
                        rs.getString("rejection_reason"),
                        rs.getString("cancellation_reason"),
                        rs.getString("idempotency_key"),
                        instantOrNull(rs.getTimestamp("fulfilment_started_at_utc")),
                        rs.getTimestamp("created_at_utc").toInstant(),
                        rs.getTimestamp("updated_at_utc").toInstant()),
                filters.args()).stream().findFirst();
    }
    public void insert(Order o) {
        // The order and its lines in one statement: one round trip whatever the size of the order. The foreign
        // key of the lines is checked when the statement ends, so both rows are there by then.
        List<Order.OrderItem> items = o.items();
        jdbc.update(
                """
                WITH new_order AS (
                    INSERT INTO orders.orders (id, order_number, customer_id, customer_name, customer_email, shipping_street, shipping_city, shipping_country, shipping_postal_code, currency, total_amount, status, carrier, tracking_code, rejection_reason, cancellation_reason, idempotency_key, fulfilment_started_at_utc, created_at_utc, updated_at_utc)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                )
                INSERT INTO orders.order_items (id, order_id, product_id, sku, product_name, quantity, unit_price, line_total)
                SELECT unnest(?), ?, unnest(?), unnest(?), unnest(?), unnest(?), unnest(?), unnest(?)
                """,
                ps -> {
                    Connection connection = ps.getConnection();
                    ps.setObject(1, o.id());
                    ps.setString(2, o.orderNumber());
                    ps.setObject(3, o.customerId());
                    ps.setString(4, o.customerName());
                    ps.setString(5, o.customerEmail());
                    ps.setString(6, o.shippingStreet());
                    ps.setString(7, o.shippingCity());
                    ps.setString(8, o.shippingCountry());
                    ps.setString(9, o.shippingPostalCode());
                    ps.setString(10, o.currency());
                    ps.setBigDecimal(11, o.totalAmount());
                    ps.setString(12, o.status().name());
                    ps.setString(13, o.carrier());
                    ps.setString(14, o.trackingCode());
                    ps.setString(15, o.rejectionReason());
                    ps.setString(16, o.cancellationReason());
                    ps.setString(17, o.idempotencyKey());
                    ps.setTimestamp(
                            18, o.fulfilmentStartedAtUtc() == null ? null : Timestamp.from(o.fulfilmentStartedAtUtc()));
                    ps.setTimestamp(19, Timestamp.from(o.createdAtUtc()));
                    ps.setTimestamp(20, Timestamp.from(o.updatedAtUtc()));
                    ps.setArray(21, connection.createArrayOf(
                            "uuid", items.stream().map(Order.OrderItem::id).toArray()));
                    ps.setObject(22, o.id());
                    ps.setArray(23, connection.createArrayOf(
                            "uuid", items.stream().map(Order.OrderItem::productId).toArray()));
                    ps.setArray(24, connection.createArrayOf(
                            "text", items.stream().map(Order.OrderItem::sku).toArray()));
                    ps.setArray(25, connection.createArrayOf(
                            "text", items.stream().map(Order.OrderItem::productName).toArray()));
                    ps.setArray(26, connection.createArrayOf(
                            "int4", items.stream().map(Order.OrderItem::quantity).toArray()));
                    ps.setArray(27, connection.createArrayOf(
                            "numeric", items.stream().map(Order.OrderItem::unitPrice).toArray()));
                    ps.setArray(28, connection.createArrayOf(
                            "numeric", items.stream().map(Order.OrderItem::lineTotal).toArray()));
                });
        outbox.persistDomainEvents(List.of(o));
    }
    public void update(Order o) {
        jdbc.update(
                "UPDATE orders.orders SET status = ?, carrier = ?, tracking_code = ?, rejection_reason = ?, cancellation_reason = ?, fulfilment_started_at_utc = ?, updated_at_utc = ? WHERE id = ?",
                o.status().name(), o.carrier(), o.trackingCode(), o.rejectionReason(), o.cancellationReason(),
                o.fulfilmentStartedAtUtc() == null ? null : Timestamp.from(o.fulfilmentStartedAtUtc()),
                Timestamp.from(o.updatedAtUtc()), o.id());
        outbox.persistDomainEvents(List.of(o));
    }
}
