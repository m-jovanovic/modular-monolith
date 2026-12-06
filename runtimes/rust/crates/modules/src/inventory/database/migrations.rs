use sqlx::PgPool;

/// The schema this module owns; every table it touches lives here.
pub(crate) const SCHEMA: &str = "inventory";

const MIGRATION_STATEMENTS: &[&str] = &[
    "CREATE SCHEMA IF NOT EXISTS inventory",
    r#"CREATE TABLE IF NOT EXISTS inventory.schema_migrations (
        version varchar(150) PRIMARY KEY,
        applied_at_utc timestamptz NOT NULL DEFAULT now()
    )"#,
    r#"CREATE TABLE IF NOT EXISTS inventory.outbox_messages (
        id uuid PRIMARY KEY,
        type varchar(300) NOT NULL,
        content jsonb NOT NULL,
        trace_parent varchar(128) NULL,
        occurred_on_utc timestamptz NOT NULL,
        processed_on_utc timestamptz NULL,
        error varchar(2000) NULL
    )"#,
    r#"CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
        ON inventory.outbox_messages (processed_on_utc, occurred_on_utc)"#,
    r#"CREATE TABLE IF NOT EXISTS inventory.outbox_message_consumers (
        outbox_message_id uuid NOT NULL,
        name varchar(500) NOT NULL,
        PRIMARY KEY (outbox_message_id, name)
    )"#,
    r#"CREATE TABLE IF NOT EXISTS inventory.inbox_messages (
        id uuid PRIMARY KEY,
        type varchar(300) NOT NULL,
        content jsonb NOT NULL,
        occurred_on_utc timestamptz NOT NULL,
        processed_on_utc timestamptz NOT NULL
    )"#,
    r#"CREATE TABLE IF NOT EXISTS inventory.inbox_message_consumers (
        inbox_message_id uuid NOT NULL,
        name varchar(500) NOT NULL,
        PRIMARY KEY (inbox_message_id, name)
    )"#,
    r#"CREATE TABLE IF NOT EXISTS inventory.stock_items (
        id uuid PRIMARY KEY,
        product_id uuid NOT NULL,
        sku varchar(40) NOT NULL,
        product_name varchar(200) NOT NULL,
        quantity_on_hand integer NOT NULL,
        quantity_reserved integer NOT NULL,
        reorder_threshold integer NOT NULL,
        is_discontinued boolean NOT NULL,
        updated_at_utc timestamptz NOT NULL
    )"#,
    "CREATE UNIQUE INDEX IF NOT EXISTS ix_stock_items_product_id ON inventory.stock_items (product_id)",
    "CREATE UNIQUE INDEX IF NOT EXISTS ix_stock_items_sku ON inventory.stock_items (sku)",
    r#"CREATE TABLE IF NOT EXISTS inventory.stock_movements (
        id uuid PRIMARY KEY,
        stock_item_id uuid NOT NULL,
        product_id uuid NOT NULL,
        sku varchar(40) NOT NULL,
        movement_type varchar(30) NOT NULL,
        quantity_delta integer NOT NULL,
        reference varchar(250) NOT NULL,
        occurred_at_utc timestamptz NOT NULL
    )"#,
    r#"CREATE INDEX IF NOT EXISTS ix_stock_movements_product_id_occurred_at_utc
        ON inventory.stock_movements (product_id, occurred_at_utc)"#,
    r#"CREATE TABLE IF NOT EXISTS inventory.stock_reservations (
        id uuid PRIMARY KEY,
        order_id uuid NOT NULL,
        order_number varchar(40) NOT NULL,
        recipient_name varchar(200) NOT NULL,
        shipping_street varchar(250) NOT NULL,
        shipping_city varchar(100) NOT NULL,
        shipping_country varchar(100) NOT NULL,
        shipping_postal_code varchar(30) NOT NULL,
        status varchar(30) NOT NULL,
        rejection_reason varchar(1000) NULL,
        created_at_utc timestamptz NOT NULL,
        updated_at_utc timestamptz NOT NULL
    )"#,
    "CREATE UNIQUE INDEX IF NOT EXISTS ix_stock_reservations_order_id ON inventory.stock_reservations (order_id)",
    r#"CREATE TABLE IF NOT EXISTS inventory.stock_reservation_lines (
        id uuid PRIMARY KEY,
        stock_reservation_id uuid NOT NULL REFERENCES inventory.stock_reservations(id) ON DELETE CASCADE,
        product_id uuid NOT NULL,
        sku varchar(40) NOT NULL,
        product_name varchar(200) NOT NULL,
        quantity integer NOT NULL
    )"#,
    r#"CREATE INDEX IF NOT EXISTS ix_stock_reservation_lines_stock_reservation_id
        ON inventory.stock_reservation_lines (stock_reservation_id)"#,
    "CREATE TABLE IF NOT EXISTS inventory.cancelled_orders (order_id uuid PRIMARY KEY)",
    r#"CREATE TABLE IF NOT EXISTS inventory.purchase_orders (
    id uuid PRIMARY KEY,
    product_id uuid NOT NULL REFERENCES inventory.stock_items(product_id) ON DELETE RESTRICT,
    supplier varchar(120) NOT NULL,
    ordered_quantity integer NOT NULL CHECK (ordered_quantity BETWEEN 1 AND 1000000),
    received_quantity integer NOT NULL CHECK (received_quantity BETWEEN 0 AND ordered_quantity),
    status varchar(30) NOT NULL CHECK (status IN ('Open', 'PartiallyReceived', 'Received', 'Cancelled')),
    created_at_utc timestamptz NOT NULL,
    updated_at_utc timestamptz NOT NULL
)"#,
    "CREATE INDEX IF NOT EXISTS ix_purchase_orders_product_id ON inventory.purchase_orders (product_id)",
    "CREATE INDEX IF NOT EXISTS ix_purchase_orders_created_at_utc ON inventory.purchase_orders (created_at_utc)",
    r#"CREATE TABLE IF NOT EXISTS inventory.purchase_order_receipts (
    purchase_order_id uuid NOT NULL REFERENCES inventory.purchase_orders(id) ON DELETE CASCADE,
    receipt_reference varchar(100) NOT NULL,
    quantity integer NOT NULL CHECK (quantity BETWEEN 1 AND 1000000),
    PRIMARY KEY (purchase_order_id, receipt_reference)
)"#,
    // 20261206083824_OutboxRetries: bounded outbox retries with a backoff timestamp.
    "ALTER TABLE inventory.outbox_messages ADD COLUMN IF NOT EXISTS attempt_count integer NOT NULL DEFAULT 0",
    "ALTER TABLE inventory.outbox_messages ADD COLUMN IF NOT EXISTS next_attempt_on_utc timestamptz NULL",
];

pub async fn migrate_inventory_schema(pool: &PgPool) -> Result<(), String> {
    for stmt in MIGRATION_STATEMENTS {
        sqlx::query(stmt)
            .execute(pool)
            .await
            .map_err(|e| format!("Inventory DDL failed: {e}"))?;
    }
    sqlx::query(
        "INSERT INTO inventory.schema_migrations (version) VALUES ('20261202105254_InitialCreate'), ('20261204143824_SupplierPurchaseOrders'), ('20261206083824_OutboxRetries') ON CONFLICT (version) DO NOTHING",
    )
    .execute(pool)
    .await
    .map_err(|e| format!("Inventory schema_migrations insert failed: {e}"))?;
    Ok(())
}
