package io.modularmonolith.modules.catalog.database;

import io.modularmonolith.common.ModuleSchemaMigration;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

public final class CatalogSchemaMigration implements ModuleSchemaMigration {
    public static final String SCHEMA = "catalog";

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
        // 20261206083820_OutboxRetries: bounded outbox retries with a backoff timestamp.
        jdbc.execute("ALTER TABLE catalog.outbox_messages ADD COLUMN IF NOT EXISTS attempt_count integer NOT NULL DEFAULT 0");
        jdbc.execute("ALTER TABLE catalog.outbox_messages ADD COLUMN IF NOT EXISTS next_attempt_on_utc timestamptz NULL");
        jdbc.update("INSERT INTO catalog.schema_migrations (version) VALUES (?) ON CONFLICT DO NOTHING", "20261206083820_OutboxRetries");
    }
}
