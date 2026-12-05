package io.modularmonolith.modules.catalog.database;

import io.modularmonolith.common.infrastructure.ModuleMessagingSql;
import io.modularmonolith.common.infrastructure.ModuleSchemaMigration;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

public final class CatalogSchemaMigration implements ModuleSchemaMigration {
    public static final ModuleMessagingSql MESSAGING_SQL = new ModuleMessagingSql(
            "INSERT INTO catalog.outbox_messages (id, type, content, trace_parent, occurred_on_utc) VALUES (?, ?, CAST(? AS jsonb), ?, ?)",
            "SELECT id, type, content, trace_parent, occurred_on_utc FROM catalog.outbox_messages WHERE (processed_on_utc IS NULL OR error IS NOT NULL) AND id <> ALL(CAST(? AS uuid[])) ORDER BY occurred_on_utc, id LIMIT ?",
            "SELECT EXISTS(SELECT 1 FROM catalog.outbox_message_consumers WHERE outbox_message_id = ? AND name = ?)",
            "INSERT INTO catalog.outbox_message_consumers (outbox_message_id, name) VALUES (?, ?) ON CONFLICT DO NOTHING",
            "UPDATE catalog.outbox_messages SET processed_on_utc = ?, error = ? WHERE id = ? AND (processed_on_utc IS NULL OR error IS NOT NULL)",
            "INSERT INTO catalog.inbox_message_consumers (inbox_message_id, name) SELECT ?, ? WHERE NOT EXISTS (SELECT 1 FROM catalog.inbox_message_consumers WHERE inbox_message_id = ? AND (name = ? OR name LIKE ?)) ON CONFLICT (inbox_message_id, name) DO NOTHING",
            "INSERT INTO catalog.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc) VALUES (?, ?, CAST(? AS jsonb), ?, ?) ON CONFLICT (id) DO NOTHING");

    private final JdbcTemplate jdbc;

    public CatalogSchemaMigration(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String moduleName() {
        return "Catalog";
    }

    @Override
    public String schemaName() {
        return "catalog";
    }

    @Override
    public void migrate() {
        List<String> ddl = List.of(
                "CREATE SCHEMA IF NOT EXISTS catalog",
                "CREATE TABLE IF NOT EXISTS catalog.schema_migrations (version varchar(150) PRIMARY KEY, applied_at_utc timestamptz NOT NULL DEFAULT now())",
                "CREATE TABLE IF NOT EXISTS catalog.outbox_messages (id uuid PRIMARY KEY, type varchar(300) NOT NULL, content jsonb NOT NULL, trace_parent varchar(128) NULL, occurred_on_utc timestamptz NOT NULL, processed_on_utc timestamptz NULL, error varchar(2000) NULL)",
                "CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc ON catalog.outbox_messages (processed_on_utc, occurred_on_utc)",
                "CREATE TABLE IF NOT EXISTS catalog.outbox_message_consumers (outbox_message_id uuid NOT NULL, name varchar(500) NOT NULL, PRIMARY KEY (outbox_message_id, name))",
                "CREATE TABLE IF NOT EXISTS catalog.inbox_messages (id uuid PRIMARY KEY, type varchar(300) NOT NULL, content jsonb NOT NULL, occurred_on_utc timestamptz NOT NULL, processed_on_utc timestamptz NOT NULL)",
                "CREATE TABLE IF NOT EXISTS catalog.inbox_message_consumers (inbox_message_id uuid NOT NULL, name varchar(500) NOT NULL, PRIMARY KEY (inbox_message_id, name))",
                "CREATE TABLE IF NOT EXISTS catalog.categories (id uuid PRIMARY KEY, slug varchar(80) NOT NULL, name varchar(120) NOT NULL, description varchar(500) NOT NULL, created_at_utc timestamptz NOT NULL)",
                "CREATE UNIQUE INDEX IF NOT EXISTS ix_categories_slug ON catalog.categories (slug)",
                "CREATE TABLE IF NOT EXISTS catalog.products (id uuid PRIMARY KEY, category_id uuid NOT NULL REFERENCES catalog.categories(id) ON DELETE RESTRICT, sku varchar(40) NOT NULL, name varchar(200) NOT NULL, description varchar(2000) NOT NULL, unit_price numeric(18,2) NOT NULL, currency varchar(3) NOT NULL, weight_grams integer NOT NULL, initial_stock_quantity integer NOT NULL, reorder_threshold integer NOT NULL, status varchar(30) NOT NULL, created_at_utc timestamptz NOT NULL, updated_at_utc timestamptz NOT NULL)",
                "CREATE UNIQUE INDEX IF NOT EXISTS ix_products_sku ON catalog.products (sku)",
                "CREATE INDEX IF NOT EXISTS ix_products_category_id ON catalog.products (category_id)",
                "CREATE INDEX IF NOT EXISTS ix_products_status_category_id ON catalog.products (status, category_id)");

        for (String stmt : ddl) {
            jdbc.execute(stmt);
        }
        jdbc.update("INSERT INTO catalog.schema_migrations (version) VALUES (?) ON CONFLICT DO NOTHING", "20261202_init_catalog");
    }
}
