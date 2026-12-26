import { createHash } from "node:crypto";

import { type PgPool, type PgPoolClient, setSilenceLimit } from "./database.js";

export interface ModuleSchemaRegistration {
  readonly moduleName: string;
  readonly schemaName: string;
  readonly dbContext: string;
}

export class ModuleSchemaRegistry {
  private readonly items: ModuleSchemaRegistration[] = [];

  public register(registration: ModuleSchemaRegistration): void {
    if (!this.items.some((i) => i.schemaName === registration.schemaName)) {
      this.items.push(registration);
    }
  }

  public getModules(): readonly ModuleSchemaRegistration[] {
    return [...this.items].sort((a, b) =>
      a.moduleName < b.moduleName ? -1 : a.moduleName > b.moduleName ? 1 : 0,
    );
  }
}

/** One migration that follows a module's baseline: `id` is `NNNN_snake_case_name`, numbered from 0002. */
export interface SchemaMigration {
  readonly id: string;
  readonly sql: string;
}

/** Serialises schema migrations across every runtime and instance that shares the database. */
const MIGRATION_LOCK_KEY = "modular-monolith:migrations";

/** The history row that the baseline itself records, the one EF Core writes for InitialCreate. */
const BASELINE_ID = /"__EFMigrationsHistory" \(migration_id, product_version\)\s+VALUES \('([^']+)'/;

/** Throws unless the migrations are named NNNN_snake_case_name and run from 0002 without gaps or duplicates. */
export function assertMigrationOrder(migrations: readonly SchemaMigration[]): void {
  migrations.forEach(({ id }, index) => {
    const number = String(index + 2).padStart(4, "0");
    if (!/^\d{4}_[a-z0-9_]+$/.test(id) || !id.startsWith(`${number}_`)) {
      throw new Error(
        `Unexpected migration ${id}: migrations are named NNNN_snake_case_name and numbered from 0002 without ` +
          `gaps or duplicates, so the one in this position is ${number}_<name>.`,
      );
    }
  });
}

/**
 * Brings a module's schema up to date: first the baseline (schema-sql.ts), then the numbered migrations in order.
 * Each one runs once per database, in its own transaction together with its row in
 * `<schema>."__EFMigrationsHistory"`, the table EF Core uses, so any runtime can start on a database another runtime
 * created. A migration that was edited after it was applied is an error.
 */
export async function applyModuleSchema(
  pool: PgPool,
  schema: string,
  baselineSql: string,
  migrations: readonly SchemaMigration[],
): Promise<void> {
  try {
    const baselineId = BASELINE_ID.exec(baselineSql)?.[1];
    if (baselineId === undefined) {
      throw new Error('The baseline must end by inserting its own id into "__EFMigrationsHistory".');
    }
    assertMigrationOrder(migrations);
    const all: SchemaMigration[] = [{ id: baselineId, sql: baselineSql }, ...migrations];
    for (const migration of all) {
      await applyMigration(pool, schema, migration, all.length + 1);
    }
  } catch (err) {
    throw new Error(`Schema '${schema}': ${messageOf(err)}`, { cause: err });
  }
}

/**
 * Runs one migration unless the history already holds it. The advisory lock lasts until the transaction ends and the
 * history is read under it, so of several instances starting together one runs it.
 */
async function applyMigration(
  pool: PgPool,
  schema: string,
  migration: SchemaMigration,
  nextNumber: number,
): Promise<void> {
  const client = await pool.connect();
  // An index on a large table, or the wait for another instance's migration, can take minutes.
  setSilenceLimit(client, 0);
  try {
    await client.query("BEGIN");
    await client.query("SELECT pg_advisory_xact_lock(hashtextextended($1, 0))", [MIGRATION_LOCK_KEY]);
    await applyUnderLock(client, `"${schema}"."__EFMigrationsHistory"`, migration, nextNumber);
    await client.query("COMMIT");
  } catch (err) {
    await client.query("ROLLBACK");
    throw err;
  } finally {
    setSilenceLimit(client);
    client.release();
  }
}

async function applyUnderLock(
  client: PgPoolClient,
  history: string,
  migration: SchemaMigration,
  nextNumber: number,
): Promise<void> {
  const checksum = checksumOf(migration.sql);
  // EF Core creates the history table without this column and names the columns it writes, so it is not affected.
  const addChecksum = `ALTER TABLE ${history} ADD COLUMN IF NOT EXISTS checksum character varying(64) NULL`;

  const table = await client.query<{ exists: boolean }>("SELECT to_regclass($1) IS NOT NULL AS exists", [history]);
  if (table.rows[0]?.exists === true) {
    await client.query(addChecksum);
    const applied = await client.query<{ checksum: string | null }>(
      `SELECT checksum FROM ${history} WHERE migration_id = $1`,
      [migration.id],
    );
    const row = applied.rows[0];
    if (row?.checksum === null) {
      // Applied by EF Core or by a version that kept no checksums.
      await client.query(`UPDATE ${history} SET checksum = $1 WHERE migration_id = $2`, [checksum, migration.id]);
    } else if (row !== undefined && row.checksum !== checksum) {
      throw new Error(
        `migration ${migration.id} was edited after this database applied it, so the edit was not applied. ` +
          "Restore the original SQL and put the change in a new migration " +
          `(${String(nextNumber).padStart(4, "0")}_<name>). ` +
          "Only if this is a disposable local database, recreate it instead.",
      );
    }
    if (row !== undefined) {
      return;
    }
  }

  try {
    await client.query(migration.sql);
  } catch (err) {
    throw new Error(`migration ${migration.id} failed and was rolled back: ${messageOf(err)}`, { cause: err });
  }
  await client.query(addChecksum);
  // The baseline has already inserted its own row.
  await client.query(
    `INSERT INTO ${history} (migration_id, product_version, checksum) VALUES ($1, 'sql', $2)
     ON CONFLICT (migration_id) DO UPDATE SET checksum = EXCLUDED.checksum`,
    [migration.id, checksum],
  );
}

/**
 * SHA-256 of the SQL without surrounding whitespace and with LF line endings, so a Windows checkout and every
 * runtime get the same value.
 */
function checksumOf(sql: string): string {
  return createHash("sha256")
    .update(sql.replaceAll("\r\n", "\n").replace(/^[ \t\n]+|[ \t\n]+$/g, ""))
    .digest("hex");
}

function messageOf(err: unknown): string {
  return err instanceof Error ? err.message : String(err);
}
