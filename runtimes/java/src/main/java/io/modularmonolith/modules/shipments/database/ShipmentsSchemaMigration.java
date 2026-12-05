package io.modularmonolith.modules.shipments.database;

import io.modularmonolith.common.infrastructure.ModuleMessagingSql;
import io.modularmonolith.common.infrastructure.ModuleSchemaMigration;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

public final class ShipmentsSchemaMigration implements ModuleSchemaMigration {
    public static final ModuleMessagingSql MESSAGING_SQL = new ModuleMessagingSql(
            "INSERT INTO shipments.outbox_messages (id, type, content, trace_parent, occurred_on_utc) VALUES (?, ?, CAST(? AS jsonb), ?, ?)",
            "SELECT id, type, content, trace_parent, occurred_on_utc FROM shipments.outbox_messages WHERE (processed_on_utc IS NULL OR error IS NOT NULL) AND id <> ALL(CAST(? AS uuid[])) ORDER BY occurred_on_utc, id LIMIT ?",
            "SELECT EXISTS(SELECT 1 FROM shipments.outbox_message_consumers WHERE outbox_message_id = ? AND name = ?)",
            "INSERT INTO shipments.outbox_message_consumers (outbox_message_id, name) VALUES (?, ?) ON CONFLICT DO NOTHING",
            "UPDATE shipments.outbox_messages SET processed_on_utc = ?, error = ? WHERE id = ? AND (processed_on_utc IS NULL OR error IS NOT NULL)",
            "INSERT INTO shipments.inbox_message_consumers (inbox_message_id, name) SELECT ?, ? WHERE NOT EXISTS (SELECT 1 FROM shipments.inbox_message_consumers WHERE inbox_message_id = ? AND (name = ? OR name LIKE ?)) ON CONFLICT (inbox_message_id, name) DO NOTHING",
            "INSERT INTO shipments.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc) VALUES (?, ?, CAST(? AS jsonb), ?, ?) ON CONFLICT (id) DO NOTHING");

    private final JdbcTemplate jdbc;

    public ShipmentsSchemaMigration(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String moduleName() {
        return "Shipments";
    }

    @Override
    public String schemaName() {
        return "shipments";
    }

    @Override
    public void migrate() {
        List<String> ddl = List.of(
                "CREATE SCHEMA IF NOT EXISTS shipments",
                "CREATE TABLE IF NOT EXISTS shipments.cancelled_orders (order_id uuid PRIMARY KEY)",
                "CREATE TABLE IF NOT EXISTS shipments.schema_migrations (version varchar(150) PRIMARY KEY, applied_at_utc timestamptz NOT NULL DEFAULT now())",
                "CREATE TABLE IF NOT EXISTS shipments.outbox_messages (id uuid PRIMARY KEY, type varchar(300) NOT NULL, content jsonb NOT NULL, trace_parent varchar(128) NULL, occurred_on_utc timestamptz NOT NULL, processed_on_utc timestamptz NULL, error varchar(2000) NULL)",
                "CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc ON shipments.outbox_messages (processed_on_utc, occurred_on_utc)",
                "CREATE TABLE IF NOT EXISTS shipments.outbox_message_consumers (outbox_message_id uuid NOT NULL, name varchar(500) NOT NULL, PRIMARY KEY (outbox_message_id, name))",
                "CREATE TABLE IF NOT EXISTS shipments.inbox_messages (id uuid PRIMARY KEY, type varchar(300) NOT NULL, content jsonb NOT NULL, occurred_on_utc timestamptz NOT NULL, processed_on_utc timestamptz NOT NULL)",
                "CREATE TABLE IF NOT EXISTS shipments.inbox_message_consumers (inbox_message_id uuid NOT NULL, name varchar(500) NOT NULL, PRIMARY KEY (inbox_message_id, name))",
                "CREATE TABLE IF NOT EXISTS shipments.shipments (id uuid PRIMARY KEY, shipment_number varchar(40) NOT NULL, order_id uuid NOT NULL, order_number varchar(40) NOT NULL, recipient_name varchar(200) NOT NULL, shipping_street varchar(250) NOT NULL, shipping_city varchar(100) NOT NULL, shipping_country varchar(100) NOT NULL, shipping_postal_code varchar(30) NOT NULL, status varchar(30) NOT NULL, carrier varchar(80) NULL, tracking_code varchar(80) NULL, created_at_utc timestamptz NOT NULL, updated_at_utc timestamptz NOT NULL, dispatched_at_utc timestamptz NULL, delivered_at_utc timestamptz NULL)",
                "ALTER TABLE shipments.shipments ADD COLUMN IF NOT EXISTS customer_id uuid",
                "CREATE INDEX IF NOT EXISTS ix_shipments_customer_id ON shipments.shipments (customer_id)",
                "CREATE UNIQUE INDEX IF NOT EXISTS ix_shipments_shipment_number ON shipments.shipments (shipment_number)",
                "CREATE UNIQUE INDEX IF NOT EXISTS ix_shipments_order_id ON shipments.shipments (order_id)",
                "CREATE INDEX IF NOT EXISTS ix_shipments_status ON shipments.shipments (status)",
                "CREATE TABLE IF NOT EXISTS shipments.shipment_items (id uuid PRIMARY KEY, shipment_id uuid NOT NULL REFERENCES shipments.shipments(id) ON DELETE CASCADE, product_id uuid NOT NULL, sku varchar(40) NOT NULL, product_name varchar(200) NOT NULL, quantity integer NOT NULL)",
                "CREATE INDEX IF NOT EXISTS ix_shipment_items_shipment_id ON shipments.shipment_items (shipment_id)");

        for (String stmt : ddl) {
            jdbc.execute(stmt);
        }
        jdbc.update("INSERT INTO shipments.schema_migrations (version) VALUES (?) ON CONFLICT DO NOTHING", "20261202_init_shipments");
    }
}
