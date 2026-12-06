use sqlx::PgPool;

/// The schema this module owns; every table it touches lives here.
pub(crate) const SCHEMA: &str = "orders";

const MIGRATION_STATEMENTS: &[&str] = &[
    "CREATE SCHEMA IF NOT EXISTS orders",
    r#"CREATE TABLE IF NOT EXISTS orders.schema_migrations (
        version varchar(150) PRIMARY KEY,
        applied_at_utc timestamptz NOT NULL DEFAULT now()
    )"#,
    r#"CREATE TABLE IF NOT EXISTS orders.outbox_messages (
        id uuid PRIMARY KEY,
        type varchar(300) NOT NULL,
        content jsonb NOT NULL,
        trace_parent varchar(128) NULL,
        occurred_on_utc timestamptz NOT NULL,
        processed_on_utc timestamptz NULL,
        error varchar(2000) NULL
    )"#,
    r#"CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
        ON orders.outbox_messages (processed_on_utc, occurred_on_utc)"#,
    r#"CREATE TABLE IF NOT EXISTS orders.outbox_message_consumers (
        outbox_message_id uuid NOT NULL,
        name varchar(500) NOT NULL,
        PRIMARY KEY (outbox_message_id, name)
    )"#,
    r#"CREATE TABLE IF NOT EXISTS orders.inbox_messages (
        id uuid PRIMARY KEY,
        type varchar(300) NOT NULL,
        content jsonb NOT NULL,
        occurred_on_utc timestamptz NOT NULL,
        processed_on_utc timestamptz NOT NULL
    )"#,
    r#"CREATE TABLE IF NOT EXISTS orders.inbox_message_consumers (
        inbox_message_id uuid NOT NULL,
        name varchar(500) NOT NULL,
        PRIMARY KEY (inbox_message_id, name)
    )"#,
    r#"CREATE TABLE IF NOT EXISTS orders.customers (
        id uuid PRIMARY KEY,
        email varchar(256) NOT NULL,
        first_name varchar(100) NOT NULL,
        last_name varchar(100) NOT NULL,
        created_at_utc timestamptz NOT NULL
    )"#,
    "CREATE INDEX IF NOT EXISTS ix_customers_email ON orders.customers (email)",
    r#"CREATE TABLE IF NOT EXISTS orders.orders (
        id uuid PRIMARY KEY,
        order_number varchar(40) NOT NULL,
        customer_id uuid NOT NULL,
        customer_name varchar(200) NOT NULL,
        customer_email varchar(256) NOT NULL,
        shipping_street varchar(250) NOT NULL,
        shipping_city varchar(100) NOT NULL,
        shipping_country varchar(100) NOT NULL,
        shipping_postal_code varchar(30) NOT NULL,
        currency varchar(3) NOT NULL,
        total_amount numeric(18,2) NOT NULL,
        status varchar(30) NOT NULL,
        carrier varchar(80) NULL,
        tracking_code varchar(80) NULL,
        rejection_reason varchar(1000) NULL,
        cancellation_reason varchar(500) NULL,
        created_at_utc timestamptz NOT NULL,
        updated_at_utc timestamptz NOT NULL
    )"#,
    "CREATE UNIQUE INDEX IF NOT EXISTS ix_orders_order_number ON orders.orders (order_number)",
    "CREATE INDEX IF NOT EXISTS ix_orders_customer_id_created_at_utc ON orders.orders (customer_id, created_at_utc)",
    "CREATE INDEX IF NOT EXISTS ix_orders_status ON orders.orders (status)",
    r#"CREATE TABLE IF NOT EXISTS orders.order_items (
        id uuid PRIMARY KEY,
        order_id uuid NOT NULL REFERENCES orders.orders(id) ON DELETE CASCADE,
        product_id uuid NOT NULL,
        sku varchar(40) NOT NULL,
        product_name varchar(200) NOT NULL,
        quantity integer NOT NULL,
        unit_price numeric(18,2) NOT NULL,
        line_total numeric(18,2) NOT NULL
    )"#,
    "CREATE INDEX IF NOT EXISTS ix_order_items_order_id ON orders.order_items (order_id)",
    // 20261206083828_OutboxRetries: bounded outbox retries with a backoff timestamp.
    "ALTER TABLE orders.outbox_messages ADD COLUMN IF NOT EXISTS attempt_count integer NOT NULL DEFAULT 0",
    "ALTER TABLE orders.outbox_messages ADD COLUMN IF NOT EXISTS next_attempt_on_utc timestamptz NULL",
];

pub async fn migrate_orders_schema(pool: &PgPool) -> Result<(), String> {
    for stmt in MIGRATION_STATEMENTS {
        sqlx::query(stmt)
            .execute(pool)
            .await
            .map_err(|e| format!("Orders DDL failed: {e}"))?;
    }
    sqlx::query(
        "INSERT INTO orders.schema_migrations (version) VALUES ('20261202105303_InitialCreate'), ('20261206083828_OutboxRetries') ON CONFLICT (version) DO NOTHING",
    )
    .execute(pool)
    .await
    .map_err(|e| format!("Orders schema_migrations insert failed: {e}"))?;
    Ok(())
}
