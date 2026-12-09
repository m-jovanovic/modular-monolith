import { AsyncLocalStorage } from "node:async_hooks";
import pg from "pg";
import type { PgConnectionOptions } from "./config.js";

const { Pool } = pg;
export type PgPool = pg.Pool;
export type PgPoolClient = pg.PoolClient;

export interface SchemaTransactionContext {
  readonly schemaName: string;
  readonly client: PgPoolClient;
  onAfterCommit(callback: () => void): void;
}

const txStorage = new AsyncLocalStorage<ReadonlyMap<string, SchemaTransactionContext>>();

/** All six runtimes cap their database connections at 64, so they offer PostgreSQL the same concurrency. */
export const DATABASE_POOL_SIZE = 64;

/** `max` is this process's share of the 64 connections when the runtime runs several worker processes. */
export function createPgPool(options: PgConnectionOptions, max: number = DATABASE_POOL_SIZE): PgPool {
  if (options.connectionString) {
    return new Pool({
      connectionString: options.connectionString,
      max,
      idleTimeoutMillis: 30_000,
    });
  }

  return new Pool({
    host: options.host ?? "localhost",
    port: options.port ?? 5432,
    database: options.database ?? "modular_monolith",
    user: options.user ?? "modular_monolith",
    password: options.password ?? "",
    ssl: options.ssl ? { rejectUnauthorized: false } : false,
    max,
    idleTimeoutMillis: 30_000,
  });
}

/** Runs read-only projection queries on the pool. */
export class DbQueryExecutor {
  private readonly pool: PgPool;

  public constructor(pool: PgPool) {
    this.pool = pool;
  }

  public async query<TRow extends Record<string, unknown>>(
    sql: string,
    params: readonly unknown[] = [],
  ): Promise<readonly TRow[]> {
    const res = await this.pool.query<TRow>(sql, [...params]);
    return res.rows;
  }
}

export function getActiveSchemaTransaction(schemaName: string): SchemaTransactionContext | undefined {
  return txStorage.getStore()?.get(schemaName);
}

export async function runInSchemaTransaction<T>(
  pool: PgPool,
  schemaName: string,
  work: (tx: SchemaTransactionContext) => Promise<T>,
): Promise<T> {
  const existingMap = txStorage.getStore();
  const existingTx = existingMap?.get(schemaName);
  if (existingTx) {
    return work(existingTx);
  }

  const client = await pool.connect();
  const afterCommitCallbacks: Array<() => void> = [];
  const txContext: SchemaTransactionContext = {
    schemaName,
    client,
    onAfterCommit(callback: () => void): void {
      afterCommitCallbacks.push(callback);
    },
  };

  const nextMap = new Map<string, SchemaTransactionContext>(existingMap ?? []);
  nextMap.set(schemaName, txContext);

  try {
    await client.query("BEGIN");
    const outcome = await txStorage.run(nextMap, () => work(txContext));
    await client.query("COMMIT");
    for (const cb of afterCommitCallbacks) {
      try {
        cb();
      } catch {
        // Non-fatal post-commit hook
      }
    }
    return outcome;
  } catch (err) {
    try {
      await client.query("ROLLBACK");
    } catch {
      // Ignore rollback errors
    }
    throw err;
  } finally {
    client.release();
  }
}

export async function verifyZeroPublicSchemaTables(pool: PgPool): Promise<void> {
  const sql = `
    SELECT table_name
    FROM information_schema.tables
    WHERE table_schema = 'public'
      AND table_type = 'BASE TABLE'
    ORDER BY table_name;
  `;
  const res = await pool.query<{ table_name: string }>(sql);
  if (res.rows.length > 0) {
    const leaked = res.rows.map((r) => r.table_name).join(", ");
    throw new Error(`Schema isolation violation: tables found in 'public' schema: ${leaked}`);
  }
}
