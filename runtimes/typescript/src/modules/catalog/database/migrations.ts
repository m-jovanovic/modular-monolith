import { applyModuleSchemaMigration } from "../../../common/migration.js";
import { type PgPool } from "../../../common/database.js";
import { CATALOG_SCHEMA } from "./schema.js";

const CATALOG_DOMAIN_DDL = `
CREATE TABLE IF NOT EXISTS catalog.categories (
    id uuid PRIMARY KEY,
    slug varchar(80) NOT NULL,
    name varchar(120) NOT NULL,
    description varchar(500) NOT NULL,
    created_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_categories_slug ON catalog.categories (slug);

CREATE TABLE IF NOT EXISTS catalog.products (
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
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_products_sku ON catalog.products (sku);
CREATE INDEX IF NOT EXISTS ix_products_category_id ON catalog.products (category_id);
CREATE INDEX IF NOT EXISTS ix_products_status_category_id ON catalog.products (status, category_id);
`;

export async function migrateCatalogModule(pool: PgPool): Promise<void> {
  await applyModuleSchemaMigration({
    pool,
    schemaName: CATALOG_SCHEMA,
    version: "20261202105245_InitialCreate",
    domainDdlSql: CATALOG_DOMAIN_DDL,
  });
  // Bounded outbox retries: attempt_count + next_attempt_on_utc (columns come from the common outbox DDL).
  await applyModuleSchemaMigration({
    pool,
    schemaName: CATALOG_SCHEMA,
    version: "20261206083820_OutboxRetries",
    domainDdlSql: "",
  });
}
