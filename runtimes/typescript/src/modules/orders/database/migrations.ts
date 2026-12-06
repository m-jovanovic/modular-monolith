import { applyModuleSchemaMigration } from "../../../common/migration.js";
import { type PgPool } from "../../../common/database.js";
import { ORDERS_SCHEMA } from "./schema.js";

const ORDERS_DOMAIN_DDL = `
CREATE TABLE IF NOT EXISTS orders.customers (
    id uuid PRIMARY KEY,
    email varchar(256) NOT NULL,
    first_name varchar(100) NOT NULL,
    last_name varchar(100) NOT NULL,
    created_at_utc timestamptz NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_customers_email ON orders.customers (email);

CREATE TABLE IF NOT EXISTS orders.orders (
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
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_orders_order_number ON orders.orders (order_number);
CREATE INDEX IF NOT EXISTS ix_orders_customer_id_created_at_utc ON orders.orders (customer_id, created_at_utc);
CREATE INDEX IF NOT EXISTS ix_orders_status ON orders.orders (status);

CREATE TABLE IF NOT EXISTS orders.order_items (
    id uuid PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES orders.orders(id) ON DELETE CASCADE,
    product_id uuid NOT NULL,
    sku varchar(40) NOT NULL,
    product_name varchar(200) NOT NULL,
    quantity integer NOT NULL,
    unit_price numeric(18,2) NOT NULL,
    line_total numeric(18,2) NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_order_items_order_id ON orders.order_items (order_id);
`;

export async function migrateOrdersModule(pool: PgPool): Promise<void> {
  await applyModuleSchemaMigration({
    pool,
    schemaName: ORDERS_SCHEMA,
    version: "20261202105303_InitialCreate",
    domainDdlSql: ORDERS_DOMAIN_DDL,
  });
  // Bounded outbox retries: attempt_count + next_attempt_on_utc (columns come from the common outbox DDL).
  await applyModuleSchemaMigration({
    pool,
    schemaName: ORDERS_SCHEMA,
    version: "20261206083828_OutboxRetries",
    domainDdlSql: "",
  });
}
