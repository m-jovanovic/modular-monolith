import { applyModuleSchemaMigration } from "../../../common/migration.js";
import { type PgPool } from "../../../common/database.js";
import { SHIPMENTS_SCHEMA } from "./schema.js";

const SHIPMENTS_DOMAIN_DDL = `
CREATE TABLE IF NOT EXISTS shipments.cancelled_orders (order_id uuid PRIMARY KEY);

CREATE TABLE IF NOT EXISTS shipments.shipments (
    id uuid PRIMARY KEY,
    shipment_number varchar(40) NOT NULL,
    order_id uuid NOT NULL,
    order_number varchar(40) NOT NULL,
    recipient_name varchar(200) NOT NULL,
    shipping_street varchar(250) NOT NULL,
    shipping_city varchar(100) NOT NULL,
    shipping_country varchar(100) NOT NULL,
    shipping_postal_code varchar(30) NOT NULL,
    status varchar(30) NOT NULL,
    carrier varchar(80) NULL,
    tracking_code varchar(80) NULL,
    created_at_utc timestamptz NOT NULL,
    updated_at_utc timestamptz NOT NULL,
    dispatched_at_utc timestamptz NULL,
    delivered_at_utc timestamptz NULL
);
ALTER TABLE shipments.shipments ADD COLUMN IF NOT EXISTS customer_id uuid;
DROP INDEX IF EXISTS shipments.ix_shipments_customer_id;
CREATE INDEX IF NOT EXISTS ix_shipments_customer_id_created_at_utc ON shipments.shipments (customer_id, created_at_utc);
CREATE UNIQUE INDEX IF NOT EXISTS ix_shipments_shipment_number ON shipments.shipments (shipment_number);
CREATE UNIQUE INDEX IF NOT EXISTS ix_shipments_order_id ON shipments.shipments (order_id);
CREATE INDEX IF NOT EXISTS ix_shipments_status ON shipments.shipments (status);

CREATE TABLE IF NOT EXISTS shipments.shipment_items (
    id uuid PRIMARY KEY,
    shipment_id uuid NOT NULL REFERENCES shipments.shipments(id) ON DELETE CASCADE,
    product_id uuid NOT NULL,
    sku varchar(40) NOT NULL,
    product_name varchar(200) NOT NULL,
    quantity integer NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_shipment_items_shipment_id ON shipments.shipment_items (shipment_id);
`;

export async function migrateShipmentsModule(pool: PgPool): Promise<void> {
  await applyModuleSchemaMigration({
    pool,
    schemaName: SHIPMENTS_SCHEMA,
    version: "20261202105313_InitialCreate",
    domainDdlSql: SHIPMENTS_DOMAIN_DDL,
  });
  // Bounded outbox retries: attempt_count + next_attempt_on_utc (columns come from the common outbox DDL).
  await applyModuleSchemaMigration({
    pool,
    schemaName: SHIPMENTS_SCHEMA,
    version: "20261206083833_OutboxRetries",
    domainDdlSql: "",
  });
}
