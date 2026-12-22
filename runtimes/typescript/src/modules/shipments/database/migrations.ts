import { type PgPool } from "../../../common/database.js";
import { applyModuleSchema, type SchemaMigration } from "../../../common/migration.js";
import { SHIPMENTS_SCHEMA_SQL } from "./schema-sql.js";
import { SHIPMENTS_SCHEMA } from "./schema.js";

/**
 * The migrations that follow the baseline in schema-sql.ts, oldest first. Append one per schema change and never edit
 * one that a database has already applied:
 * `{ id: "0002_add_note", sql: String.raw`ALTER TABLE shipments.<table> ADD COLUMN note text NULL;` }`
 */
export const MIGRATIONS: readonly SchemaMigration[] = [];

export async function migrateShipmentsModule(pool: PgPool): Promise<void> {
  await applyModuleSchema(pool, SHIPMENTS_SCHEMA, SHIPMENTS_SCHEMA_SQL, MIGRATIONS);
}
