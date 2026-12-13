import { AsyncLocalStorage } from "node:async_hooks";
import pg from "pg";
import type { PgConnectionOptions, PgSslMode } from "./config.js";
import { logger } from "./logger.js";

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

/** How long a caller waits for a pooled connection (or a new one) before the query fails instead of hanging. */
export const DATABASE_CONNECTION_TIMEOUT_MS = 15_000;

/**
 * An outbox batch holds one connection while the handlers it publishes to need their own, so each module needs two
 * connections in this process. Throws a clear startup error when `Server__Workers` leaves fewer than that.
 */
export function requireConnectionsPerModule(poolMax: number, moduleCount: number, workers: number): void {
  const required = 2 * moduleCount;
  if (poolMax < required) {
    throw new Error(
      `Server__Workers=${workers} leaves each process ${poolMax} of the ${DATABASE_POOL_SIZE} database connections, ` +
        `but ${moduleCount} modules need at least ${required}. Run at most ${Math.floor(DATABASE_POOL_SIZE / required)} workers.`,
    );
  }
}

/** The node-postgres `ssl` option for an SSL mode: `require` encrypts only, the verify modes check the certificate. */
export function pgSslOptions(sslMode: PgSslMode | undefined): pg.PoolConfig["ssl"] {
  switch (sslMode) {
    case "require":
      return { rejectUnauthorized: false };
    case "verify-ca":
      return { rejectUnauthorized: true, checkServerIdentity: () => undefined };
    case "verify-full":
      return { rejectUnauthorized: true };
    default:
      return false;
  }
}

/** `max` is this process's share of the 64 connections when the runtime runs several worker processes. */
export function createPgPool(options: PgConnectionOptions, max: number = DATABASE_POOL_SIZE): PgPool {
  const shared = { max, idleTimeoutMillis: 30_000, connectionTimeoutMillis: DATABASE_CONNECTION_TIMEOUT_MS };
  const pool = options.connectionString
    ? new Pool({ connectionString: options.connectionString, ...shared })
    : new Pool({
        host: options.host ?? "localhost",
        port: options.port ?? 5432,
        database: options.database ?? "modular_monolith",
        user: options.user ?? "modular_monolith",
        password: options.password ?? "",
        ssl: pgSslOptions(options.sslMode),
        ...shared,
      });

  // A lost connection must be logged, never thrown: an `error` event with no listener ends the process.
  pool.on("error", (err) => {
    logger.error("Idle PostgreSQL connection failed and was removed from the pool", { "exception.message": err.message });
  });
  pool.on("connect", (client) => {
    client.on("error", (err) => {
      logger.error("PostgreSQL connection failed", { "exception.message": err.message });
    });
  });
  return pool;
}

/** True when `error` is PostgreSQL's unique violation (23505) of the named index or constraint. */
export function isUniqueViolation(error: unknown, constraint: string): boolean {
  const pgError = error as { code?: string; constraint?: string } | null;
  return pgError?.code === "23505" && pgError.constraint === constraint;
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
