package io.modularmonolith.modules.orders.database;

import io.modularmonolith.common.infrastructure.ModuleMessagingSql;
import io.modularmonolith.common.infrastructure.ModuleSchemaMigration;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

public final class OrdersSchemaMigration implements ModuleSchemaMigration {
    public static final ModuleMessagingSql MESSAGING_SQL = new ModuleMessagingSql(
            "INSERT INTO orders.outbox_messages (id, type, content, trace_parent, occurred_on_utc) VALUES (?, ?, CAST(? AS jsonb), ?, ?)",
            "SELECT id, type, content, trace_parent, occurred_on_utc FROM orders.outbox_messages WHERE (processed_on_utc IS NULL OR error IS NOT NULL) AND id <> ALL(CAST(? AS uuid[])) ORDER BY occurred_on_utc, id LIMIT ?",
            "SELECT EXISTS(SELECT 1 FROM orders.outbox_message_consumers WHERE outbox_message_id = ? AND name = ?)",
            "INSERT INTO orders.outbox_message_consumers (outbox_message_id, name) VALUES (?, ?) ON CONFLICT DO NOTHING",
            "UPDATE orders.outbox_messages SET processed_on_utc = ?, error = ? WHERE id = ? AND (processed_on_utc IS NULL OR error IS NOT NULL)",
            "INSERT INTO orders.inbox_message_consumers (inbox_message_id, name) SELECT ?, ? WHERE NOT EXISTS (SELECT 1 FROM orders.inbox_message_consumers WHERE inbox_message_id = ? AND (name = ? OR name LIKE ?)) ON CONFLICT (inbox_message_id, name) DO NOTHING",
            "INSERT INTO orders.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc) VALUES (?, ?, CAST(? AS jsonb), ?, ?) ON CONFLICT (id) DO NOTHING");

    private final JdbcTemplate jdbc;

    public OrdersSchemaMigration(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String moduleName() {
        return "Orders";
    }

    @Override
    public String schemaName() {
        return "orders";
    }

    @Override
    public void migrate() {
        List<String> ddl = List.of(
                "CREATE SCHEMA IF NOT EXISTS orders",
                "CREATE TABLE IF NOT EXISTS orders.schema_migrations (version varchar(150) PRIMARY KEY, applied_at_utc timestamptz NOT NULL DEFAULT now())",
                "CREATE TABLE IF NOT EXISTS orders.outbox_messages (id uuid PRIMARY KEY, type varchar(300) NOT NULL, content jsonb NOT NULL, trace_parent varchar(128) NULL, occurred_on_utc timestamptz NOT NULL, processed_on_utc timestamptz NULL, error varchar(2000) NULL)",
                "CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc ON orders.outbox_messages (processed_on_utc, occurred_on_utc)",
                "CREATE TABLE IF NOT EXISTS orders.outbox_message_consumers (outbox_message_id uuid NOT NULL, name varchar(500) NOT NULL, PRIMARY KEY (outbox_message_id, name))",
                "CREATE TABLE IF NOT EXISTS orders.inbox_messages (id uuid PRIMARY KEY, type varchar(300) NOT NULL, content jsonb NOT NULL, occurred_on_utc timestamptz NOT NULL, processed_on_utc timestamptz NOT NULL)",
                "CREATE TABLE IF NOT EXISTS orders.inbox_message_consumers (inbox_message_id uuid NOT NULL, name varchar(500) NOT NULL, PRIMARY KEY (inbox_message_id, name))",
                "CREATE TABLE IF NOT EXISTS orders.customers (id uuid PRIMARY KEY, email varchar(256) NOT NULL, first_name varchar(100) NOT NULL, last_name varchar(100) NOT NULL, created_at_utc timestamptz NOT NULL)",
                "CREATE INDEX IF NOT EXISTS ix_customers_email ON orders.customers (email)",
                "CREATE TABLE IF NOT EXISTS orders.orders (id uuid PRIMARY KEY, order_number varchar(40) NOT NULL, customer_id uuid NOT NULL, customer_name varchar(200) NOT NULL, customer_email varchar(256) NOT NULL, shipping_street varchar(250) NOT NULL, shipping_city varchar(100) NOT NULL, shipping_country varchar(100) NOT NULL, shipping_postal_code varchar(30) NOT NULL, currency varchar(3) NOT NULL, total_amount numeric(18,2) NOT NULL, status varchar(30) NOT NULL, carrier varchar(80) NULL, tracking_code varchar(80) NULL, rejection_reason varchar(1000) NULL, cancellation_reason varchar(500) NULL, created_at_utc timestamptz NOT NULL, updated_at_utc timestamptz NOT NULL)",
                "CREATE UNIQUE INDEX IF NOT EXISTS ix_orders_order_number ON orders.orders (order_number)",
                "CREATE INDEX IF NOT EXISTS ix_orders_customer_id_created_at_utc ON orders.orders (customer_id, created_at_utc)",
                "CREATE INDEX IF NOT EXISTS ix_orders_status ON orders.orders (status)",
                "CREATE TABLE IF NOT EXISTS orders.order_items (id uuid PRIMARY KEY, order_id uuid NOT NULL REFERENCES orders.orders(id) ON DELETE CASCADE, product_id uuid NOT NULL, sku varchar(40) NOT NULL, product_name varchar(200) NOT NULL, quantity integer NOT NULL, unit_price numeric(18,2) NOT NULL, line_total numeric(18,2) NOT NULL)",
                "CREATE INDEX IF NOT EXISTS ix_order_items_order_id ON orders.order_items (order_id)");

        for (String stmt : ddl) {
            jdbc.execute(stmt);
        }
        jdbc.update("INSERT INTO orders.schema_migrations (version) VALUES (?) ON CONFLICT DO NOTHING", "20261202_init_orders");
    }
}
