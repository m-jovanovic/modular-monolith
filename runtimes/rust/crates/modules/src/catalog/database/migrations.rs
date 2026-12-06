use sqlx::PgPool;

/// The schema this module owns; every table it touches lives here.
pub(crate) const SCHEMA: &str = "catalog";

const MIGRATION_STATEMENTS: &[&str] = &[
    "CREATE SCHEMA IF NOT EXISTS catalog",
    r#"CREATE TABLE IF NOT EXISTS catalog.schema_migrations (
        version varchar(150) PRIMARY KEY,
        applied_at_utc timestamptz NOT NULL DEFAULT now()
    )"#,
    r#"CREATE TABLE IF NOT EXISTS catalog.outbox_messages (
        id uuid PRIMARY KEY,
        type varchar(300) NOT NULL,
        content jsonb NOT NULL,
        trace_parent varchar(128) NULL,
        occurred_on_utc timestamptz NOT NULL,
        processed_on_utc timestamptz NULL,
        error varchar(2000) NULL
    )"#,
    r#"CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
        ON catalog.outbox_messages (processed_on_utc, occurred_on_utc)"#,
    r#"CREATE TABLE IF NOT EXISTS catalog.outbox_message_consumers (
        outbox_message_id uuid NOT NULL,
        name varchar(500) NOT NULL,
        PRIMARY KEY (outbox_message_id, name)
    )"#,
    r#"CREATE TABLE IF NOT EXISTS catalog.inbox_messages (
        id uuid PRIMARY KEY,
        type varchar(300) NOT NULL,
        content jsonb NOT NULL,
        occurred_on_utc timestamptz NOT NULL,
        processed_on_utc timestamptz NOT NULL
    )"#,
    r#"CREATE TABLE IF NOT EXISTS catalog.inbox_message_consumers (
        inbox_message_id uuid NOT NULL,
        name varchar(500) NOT NULL,
        PRIMARY KEY (inbox_message_id, name)
    )"#,
    r#"CREATE TABLE IF NOT EXISTS catalog.categories (
        id uuid PRIMARY KEY,
        slug varchar(80) NOT NULL,
        name varchar(120) NOT NULL,
        description varchar(500) NOT NULL,
        created_at_utc timestamptz NOT NULL
    )"#,
    "CREATE UNIQUE INDEX IF NOT EXISTS ix_categories_slug ON catalog.categories (slug)",
    r#"CREATE TABLE IF NOT EXISTS catalog.products (
        id uuid PRIMARY KEY,
        category_id uuid NOT NULL REFERENCES catalog.categories(id) ON DELETE RESTRICT,
        sku varchar(40) NOT NULL,
        name varchar(200) NOT NULL,
        description varchar(2000) NOT NULL,
        unit_price numeric(18,2) NOT NULL,
        currency varchar(3) NOT NULL,
        weight_grams integer NOT NULL,
        initial_stock_quantity integer NOT NULL,
        reorder_threshold integer NOT NULL,
        status varchar(30) NOT NULL,
        created_at_utc timestamptz NOT NULL,
        updated_at_utc timestamptz NOT NULL
    )"#,
    "CREATE UNIQUE INDEX IF NOT EXISTS ix_products_sku ON catalog.products (sku)",
    "CREATE INDEX IF NOT EXISTS ix_products_category_id ON catalog.products (category_id)",
    "CREATE INDEX IF NOT EXISTS ix_products_status_category_id ON catalog.products (status, category_id)",
    // 20261206083820_OutboxRetries: bounded outbox retries with a backoff timestamp.
    "ALTER TABLE catalog.outbox_messages ADD COLUMN IF NOT EXISTS attempt_count integer NOT NULL DEFAULT 0",
    "ALTER TABLE catalog.outbox_messages ADD COLUMN IF NOT EXISTS next_attempt_on_utc timestamptz NULL",
];

pub async fn migrate_catalog_schema(pool: &PgPool) -> Result<(), String> {
    for stmt in MIGRATION_STATEMENTS {
        sqlx::query(stmt)
            .execute(pool)
            .await
            .map_err(|e| format!("Catalog DDL failed: {e}"))?;
    }
    sqlx::query(
        "INSERT INTO catalog.schema_migrations (version) VALUES ('20261202105245_InitialCreate'), ('20261206083820_OutboxRetries') ON CONFLICT (version) DO NOTHING",
    )
    .execute(pool)
    .await
    .map_err(|e| format!("Catalog schema_migrations insert failed: {e}"))?;
    Ok(())
}
