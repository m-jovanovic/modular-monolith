import { AsyncLocalStorage } from "node:async_hooks";
import { setTimeout as delay } from "node:timers/promises";
import pg from "pg";
import type { Socket } from "node:net";
import type { PgConnectionOptions, PgSslMode } from "./config.js";
import { logger } from "./logger.js";
import "./timestamps.js";

const { Pool } = pg;
export type PgPool = pg.Pool;
export type PgPoolClient = pg.PoolClient;

export interface SchemaTransactionContext {
  readonly client: PgPoolClient;
  onAfterCommit(callback: () => void): void;
}

const txStorage = new AsyncLocalStorage<ReadonlyMap<string, SchemaTransactionContext>>();

/** All six runtimes cap their database connections at 64, so they offer PostgreSQL the same concurrency. */
export const DATABASE_POOL_SIZE = 64;

/** How long a caller waits for a pooled connection (or a new one) before the query fails instead of hanging. */
export const DATABASE_CONNECTION_TIMEOUT_MS = 15_000;

/**
 * How long a statement may wait without a byte from PostgreSQL. A server or network that disappears sends no error, and
 * without a limit the outbox and the event consumers would wait for its answer for a quarter of an hour or longer.
 */
export const DATABASE_SILENCE_LIMIT_MS = 60_000;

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
export function createPgPool(
  options: PgConnectionOptions,
  max: number = DATABASE_POOL_SIZE,
  silenceLimitMs: number = DATABASE_SILENCE_LIMIT_MS,
): PgPool {
  const shared = { max, idleTimeoutMillis: 30_000, connectionTimeoutMillis: DATABASE_CONNECTION_TIMEOUT_MS };
  const pool = options.connectionString
    ? new Pool({
        connectionString: options.connectionString,
        ...(options.sslMode && { ssl: pgSslOptions(options.sslMode) }),
        ...shared,
      })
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
    prepareStatements(client);
    closeWhenSilent(client);
    setSilenceLimit(client, silenceLimitMs);
    client.on("error", (err) => {
      logger.error("PostgreSQL connection failed", { "exception.message": err.message });
    });
  });
  return pool;
}

/** The parts of a node-postgres client that its types leave out. */
interface ClientInternals {
  readonly connection?: { readonly stream: Socket };
  /** False while a statement waits for its answer. */
  readonly readyForQuery?: boolean;
}

function closeWhenSilent(client: PgPoolClient): void {
  const internals = client as unknown as ClientInternals;
  const socket = internals.connection?.stream;
  socket?.on("timeout", () => {
    // A transaction may be silent for as long as its owner works between two statements.
    if (internals.readyForQuery === false) {
      socket.destroy(new Error("PostgreSQL did not answer in time, so its connection was closed."));
    }
  });
}

/** Sets how long the client's statements may wait without a byte from PostgreSQL; 0 for as long as they take. */
export function setSilenceLimit(client: PgPoolClient, limitMs: number = DATABASE_SILENCE_LIMIT_MS): void {
  (client as unknown as ClientInternals).connection?.stream.setTimeout(limitMs);
}

/**
 * The most distinct statements prepared on each connection, as Npgsql (Max Auto Prepare), SQLx and psycopg cap
 * theirs. Statements past the limit run unprepared.
 */
export const PREPARED_STATEMENT_LIMIT = 256;

const statementNames = new Map<string, string>();

/** The prepared statement name for a statement text, the same on every connection; undefined past the limit. */
export function preparedStatementName(text: string): string | undefined {
  let name = statementNames.get(text);
  if (name === undefined && statementNames.size < PREPARED_STATEMENT_LIMIT) {
    name = `mm_${statementNames.size}`;
    statementNames.set(text, name);
  }
  return name;
}

/**
 * Prepares every parameterized statement this connection runs, the way the other runtimes' drivers do: node-postgres
 * parses an unnamed statement on every execution, but a named one only once per connection and then only binds and
 * executes it. A statement passed as a config object (`{ text, values }`) runs unprepared, which is how a caller
 * opts out.
 */
function prepareStatements(client: PgPoolClient): void {
  if (typeof client.query !== "function") {
    return;
  }
  const query = client.query.bind(client) as (...args: unknown[]) => unknown;
  (client as unknown as { query: (...args: unknown[]) => unknown }).query = (...args: unknown[]) => {
    const [text, values, callback] = args;
    if (typeof text === "string" && Array.isArray(values) && values.length > 0) {
      const name = preparedStatementName(text);
      if (name !== undefined) {
        // Built from the text rather than a config object, which node-postgres copies on every call.
        const prepared = new pg.Query(text, values);
        Object.assign(prepared, { name });
        if (typeof callback === "function") {
          return query(prepared, callback);
        }
        return new Promise((resolve, reject) => {
          query(prepared, (err: Error | null, result: unknown) => {
            if (err) {
              // Point the stack at the caller instead of the socket read that delivered the error.
              Error.captureStackTrace(err);
              reject(err);
            } else {
              resolve(result);
            }
          });
        });
      }
    }
    return query(...args);
  };
}

/** True when `error` is PostgreSQL's unique violation (23505) of the named index or constraint. */
export function isUniqueViolation(error: unknown, constraint: string): boolean {
  const pgError = error as { code?: string; constraint?: string } | null;
  return pgError?.code === "23505" && pgError.constraint === constraint;
}

let lastTableScan: Promise<unknown> = Promise.resolve();

/**
 * Runs one search that reads a whole table at a time in this process. The scan is parallel, so a few of them would use
 * every processor of the database server and slow down everything else.
 */
export function runTableScan<T>(scan: () => Promise<T>): Promise<T> {
  const result = lastTableScan.then(scan);
  lastTableScan = result.catch(() => undefined);
  return result;
}

/** Runs read-only projection queries on the pool. */
export class DbQueryExecutor {
  private readonly pool: PgPool;

  public constructor(pool: PgPool) {
    this.pool = pool;
  }

  /** `prepare: false` plans the statement for its parameters every time instead of preparing it. */
  public async query<TRow extends Record<string, unknown>>(
    sql: string,
    params: readonly unknown[] = [],
    options: { readonly prepare?: boolean } = {},
  ): Promise<readonly TRow[]> {
    const res =
      options.prepare === false
        ? await this.pool.query<TRow>({ text: sql, values: [...params] })
        : await this.pool.query<TRow>(sql, [...params]);
    return res.rows;
  }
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

/**
 * Waits until PostgreSQL accepts connections, because the API and the database can start at the same time. After
 * `limitMs` it throws the last error, and at once for one that waiting cannot change, such as a wrong password.
 */
export async function waitForDatabase(pool: PgPool, limitMs = 20_000): Promise<void> {
  const started = performance.now();
  for (;;) {
    try {
      await pool.query("SELECT 1");
      return;
    } catch (err) {
      const startingUp = !(err instanceof pg.DatabaseError) || err.code === "57P03";
      if (!startingUp || performance.now() - started >= limitMs) {
        throw err;
      }
      await delay(500);
    }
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
