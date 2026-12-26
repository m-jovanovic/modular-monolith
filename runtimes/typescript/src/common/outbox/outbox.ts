import { setTimeout as delay } from "node:timers/promises";
import { type DomainEventHandler } from "../kernel.js";
import { getCurrentTraceParent, runWithSpan } from "../telemetry.js";
import type { Entity, IDomainEvent } from "../domain/index.js";
import type { PgPool, PgPoolClient, SchemaTransactionContext } from "../database.js";
import { logger } from "../logger.js";
import { MetricNames, metrics } from "../metrics.js";
import { toIsoUtc } from "../timestamps.js";

const VALID_SCHEMA_REGEX = /^[a-z][a-z0-9_]*$/;

/**
 * Wakes a module's outbox workers. A commit pulses it, which wakes one idle worker, never all of them.
 * While any worker is idle one shared timer wakes one of them per fallback interval, so the idle polling
 * of a module stays at one claim per interval however many workers it has.
 */
export class OutboxWakeupSignal {
  private pendingPulse = false;
  private readonly idleWorkers: (() => void)[] = [];
  private fallbackTimer: NodeJS.Timeout | null = null;

  /** Wakes one idle worker; with none idle the pulse is kept for the next worker that goes idle. */
  public pulse(): void {
    if (!this.wakeOne()) {
      this.pendingPulse = true;
    }
  }

  /** Wakes one idle worker if there is one. Unlike a pulse it is not kept when every worker is busy. */
  public wakeOne(): boolean {
    const wake = this.idleWorkers.shift();
    if (wake === undefined) {
      return false;
    }
    if (this.idleWorkers.length === 0 && this.fallbackTimer !== null) {
      clearTimeout(this.fallbackTimer);
      this.fallbackTimer = null;
    }
    wake();
    return true;
  }

  public async waitForSignalOrTimeout(fallbackMs: number): Promise<void> {
    if (this.pendingPulse) {
      this.pendingPulse = false;
      return;
    }

    await new Promise<void>((resolve) => {
      this.idleWorkers.push(resolve);
      this.armFallback(fallbackMs);
    });
  }

  private armFallback(fallbackMs: number): void {
    if (this.fallbackTimer !== null) {
      return;
    }
    this.fallbackTimer = setTimeout(() => {
      this.fallbackTimer = null;
      this.wakeOne();
      if (this.idleWorkers.length > 0) {
        this.armFallback(fallbackMs);
      }
    }, fallbackMs);
    this.fallbackTimer.unref();
  }
}

export class OutboxActivityTracker {
  private inFlightBatches = 0;

  public get isBusy(): boolean {
    return this.inFlightBatches > 0;
  }

  public enterBatch(): void {
    this.inFlightBatches += 1;
  }

  public exitBatch(): void {
    this.inFlightBatches -= 1;
  }
}

const WIRE_VERSION = ".v1";

/** "Orders.OrderPlacedDomainEvent" -> "OrderPlacedDomainEvent.v1": the only type name the outbox accepts. */
export function outboxWireName(eventType: string): string {
  return (eventType.split(".").at(-1) ?? eventType) + WIRE_VERSION;
}

export type DomainEventDeserializer = (payload: Record<string, unknown>) => IDomainEvent;

export class OutboxSerializerRegistry {
  private readonly deserializers = new Map<string, DomainEventDeserializer>();

  public register(eventType: string, deserializer: DomainEventDeserializer): void {
    this.deserializers.set(outboxWireName(eventType), deserializer);
  }

  public deserialize(wireName: string, content: string): IDomainEvent {
    const deserializer = this.deserializers.get(wireName);
    if (!deserializer) {
      throw new Error(`Unsupported outbox event type '${wireName}'.`);
    }
    // A decimal keeps its exact text, so a price never passes through a binary double.
    const payload = JSON.parse(content, (_key: string, value: unknown, context?: { source?: string }) =>
      typeof value === "number" && !Number.isSafeInteger(value) ? (context?.source ?? value) : value) as Record<string, unknown>;
    return deserializer(payload);
  }
}

export async function insertOutboxMessages(
  tx: SchemaTransactionContext,
  schemaName: string,
  entities: readonly Entity[],
  wakeupSignal: OutboxWakeupSignal,
): Promise<void> {
  if (!VALID_SCHEMA_REGEX.test(schemaName)) {
    throw new Error(`Invalid schema name '${schemaName}'.`);
  }

  const events = entities.flatMap((entity) => entity.pullDomainEvents());
  if (events.length === 0) {
    return;
  }

  const traceParent = getCurrentTraceParent();
  const only = events.length === 1 ? events[0] : undefined;
  if (only) {
    // One event, the usual case, goes in with a plain insert: the array form costs PostgreSQL about twice as
    // much for one row.
    await tx.client.query(
      `INSERT INTO ${schemaName}.outbox_messages (id, type, content, trace_parent, occurred_on_utc)
       VALUES ($1::uuid, $2::text, $3::jsonb, $4::text, $5::timestamptz)`,
      [only.id, outboxWireName(only.eventType), JSON.stringify(only), traceParent, only.occurredOnUtc],
    );
  } else {
    // Several events in one statement: one round trip whatever the number of them.
    await tx.client.query(
      `INSERT INTO ${schemaName}.outbox_messages (id, type, content, trace_parent, occurred_on_utc)
       SELECT m.id, m.type, m.content::jsonb, $4::text, m.occurred_on_utc
       FROM unnest($1::uuid[], $2::text[], $3::text[], $5::timestamptz[]) AS m(id, type, content, occurred_on_utc)`,
      [
        events.map((ev) => ev.id),
        events.map((ev) => outboxWireName(ev.eventType)),
        events.map((ev) => JSON.stringify(ev)),
        traceParent,
        events.map((ev) => ev.occurredOnUtc),
      ],
    );
  }

  tx.onAfterCommit(() => {
    wakeupSignal.pulse();
  });
}

interface OutboxRow {
  readonly id: string;
  readonly type: string;
  readonly content: string;
  readonly trace_parent: string | null;
  readonly occurred_on_utc: Date;
  readonly attempt_count: number;
}

const MIN_RETRY_DELAY_SECONDS = 1;

/**
 * The attempt count of a message that failed again, and how long it waits for the next attempt. A young message
 * waits a quarter of its age, so it is handled soon after a short outage. The quick retries count only once per
 * `retryDelaySeconds` of its age, so it is parked as late as if every wait were a full `retryDelaySeconds`.
 */
export function nextOutboxAttempt(
  attempts: number,
  ageSeconds: number,
  retryDelaySeconds: number,
): { readonly attempts: number; readonly delaySeconds: number } {
  const delaySeconds = Math.max(MIN_RETRY_DELAY_SECONDS, ageSeconds / 4);
  return delaySeconds < retryDelaySeconds
    ? { attempts: Math.max(1, attempts, 1 + Math.floor(ageSeconds / retryDelaySeconds)), delaySeconds }
    : { attempts: attempts + 1, delaySeconds: retryDelaySeconds };
}

/**
 * A worker waits this long for a message, and then leaves it to finish on its own, so one slow subscriber does not
 * hold up the module's other events. While any message is left, something is slow and the wait is short.
 */
const PATIENCE_MS = 1000;
const SHORT_PATIENCE_MS = 25;
/** Bounds the messages that finish on their own, per module. At the limit the workers wait again. */
const MAX_LEFT = 1000;
/**
 * No other process claims a left message during its lease, which is renewed until the message is finished. If the
 * process dies, the message is dispatched again when the lease ends. A normal stop gives the leases back.
 */
const LEASE_SECONDS = 5;
const LEASE_INTERVAL_MS = 1000;

const MAX_FAILED_LISTED = 100;

/** An unprocessed outbox message whose last dispatch failed. */
export interface FailedOutboxMessage {
  readonly id: string;
  readonly module: string;
  readonly type: string;
  readonly occurredOnUtc: string;
  readonly attempts: number;
  /** Every attempt is used up: the message stays until someone retries it. */
  readonly isParked: boolean;
  readonly nextAttemptOnUtc: string | null;
  readonly error: string;
}

/** The failed messages of every module, parked ones first, then newest first. */
export async function listFailedOutboxMessages(processors: readonly ModuleOutboxProcessor[]): Promise<FailedOutboxMessage[]> {
  const all: FailedOutboxMessage[] = [];
  for (const processor of processors) {
    all.push(...(await processor.listFailed()));
  }
  // The timestamps have one fixed-width format and the ids are lower-case, so both sort as text.
  const descending = (a: string, b: string): number => (a < b ? 1 : a > b ? -1 : 0);
  all.sort(
    (a, b) =>
      Number(b.isParked) - Number(a.isParked) || descending(a.occurredOnUtc, b.occurredOnUtc) || descending(a.id, b.id),
  );
  return all.slice(0, MAX_FAILED_LISTED);
}

/**
 * Makes a failed message of the named module due now and wakes its outbox. Resolves to false when the module
 * is unknown or the message is not a failed, unprocessed one.
 */
export async function retryFailedOutboxMessage(
  processors: readonly ModuleOutboxProcessor[],
  moduleName: string,
  messageId: string,
): Promise<boolean> {
  const processor = processors.find((p) => p.moduleName.toLowerCase() === moduleName.toLowerCase());
  return processor === undefined ? false : processor.retryFailed(messageId);
}

export interface OutboxOptions {
  readonly maxAttempts: number;
  readonly retryDelaySeconds: number;
  /** Processed outbox rows and inbox records older than this are deleted; zero or less keeps them. */
  readonly retentionDays?: number;
  /**
   * Messages of its batch one worker has in flight (default 1). It follows `EventBus__ConsumerConcurrency`, the
   * number of them one subscription handles at the same time.
   */
  readonly dispatchConcurrency?: number;
}

/** What one dispatched message writes back: the handlers that ran, and the error when one failed. */
interface DispatchOutcome {
  readonly row: OutboxRow;
  readonly handlersThatRan: readonly string[];
  readonly error: string | null;
}

/** The result of `work`, or null when it takes longer than `ms`. */
async function settledWithin<T>(work: Promise<T>, ms: number): Promise<T | null> {
  let timer: NodeJS.Timeout | undefined;
  const timeout = new Promise<null>((resolve) => {
    timer = setTimeout(() => {
      resolve(null);
    }, ms);
    timer.unref();
  });
  try {
    return await Promise.race([work, timeout]);
  } finally {
    clearTimeout(timer);
  }
}

/**
 * Outbox workers per module in this process. A worker keeps its connection for a whole batch while the
 * handlers it waits for need connections of their own, so the claimed batches of all modules together may
 * take at most half of the pool.
 */
export function effectiveOutboxWorkers(configured: number, poolMax: number, moduleCount: number): number {
  const poolLimit = Math.max(1, Math.floor(poolMax / (2 * Math.max(1, moduleCount))));
  return Math.min(Math.max(1, Math.floor(configured)), poolLimit);
}

const RETENTION_BATCH_SIZE = 1000;
const RETENTION_INTERVAL_MS = 60 * 60 * 1000;

/** Deletes one batch of expired processed messages and their consumer rows, returning the count. */
function purgeSql(messages: string, consumers: string, foreignKey: string): string {
  return `WITH expired AS (
      DELETE FROM ${messages}
      WHERE id IN (
        SELECT id FROM ${messages}
        WHERE processed_on_utc < now() - make_interval(days => $1)
        ORDER BY processed_on_utc
        LIMIT ${RETENTION_BATCH_SIZE})
      RETURNING id
    ), consumers AS (
      DELETE FROM ${consumers} WHERE ${foreignKey} IN (SELECT id FROM expired)
    )
    SELECT COUNT(*)::int AS deleted FROM expired`;
}

/**
 * Dispatches one module's outbox messages to its domain event handlers. A failing message is retried
 * up to maxAttempts times, retryDelaySeconds apart; after that it stays in the table as a dead letter.
 * `start(workers)` runs that many workers side by side; each claims its own batch on its own connection.
 */
export class ModuleOutboxProcessor {
  private static readonly BATCH_SIZE = 25;
  private static readonly FALLBACK_POLL_MS = 2000;

  public readonly moduleName: string;
  private readonly pool: PgPool;
  private readonly schemaName: string;
  private readonly contextName: string;
  private readonly signal: OutboxWakeupSignal;
  private readonly serializer: OutboxSerializerRegistry;
  private readonly activityTracker: OutboxActivityTracker;
  private readonly options: OutboxOptions;
  private readonly handlersByEventType: ReadonlyMap<string, readonly DomainEventHandler[]>;
  private loops: Promise<void>[] = [];
  private nextPurge = 0;
  private stopping = false;
  /** The messages that finish on their own. */
  private readonly left = new Set<string>();
  private renewal: Promise<void> = Promise.resolve();
  private stopRenewal = new AbortController();

  public constructor(params: {
    pool: PgPool;
    moduleName: string;
    schemaName: string;
    contextName: string;
    signal: OutboxWakeupSignal;
    serializer: OutboxSerializerRegistry;
    activityTracker: OutboxActivityTracker;
    handlers: readonly DomainEventHandler[];
    options: OutboxOptions;
  }) {
    if (!VALID_SCHEMA_REGEX.test(params.schemaName)) {
      throw new Error(`Invalid schema name '${params.schemaName}'.`);
    }
    this.moduleName = params.moduleName;
    this.pool = params.pool;
    this.schemaName = params.schemaName;
    this.contextName = params.contextName;
    this.signal = params.signal;
    this.serializer = params.serializer;
    this.activityTracker = params.activityTracker;
    this.options = params.options;

    const grouped = new Map<string, DomainEventHandler[]>();
    for (const h of params.handlers) {
      grouped.set(h.eventType, [...(grouped.get(h.eventType) ?? []), h]);
    }
    this.handlersByEventType = grouped;
  }

  public start(workers = 1): void {
    if (this.loops.length > 0) {
      return;
    }
    this.stopping = false;
    for (let i = 0; i < Math.max(1, workers); i += 1) {
      this.loops.push(this.runLoop());
    }
    this.stopRenewal = new AbortController();
    this.renewal = this.renewLeases(this.stopRenewal.signal);
  }

  /** Stops the workers and gives back the leases, so another process can dispatch the messages still being handled. */
  public async stop(): Promise<void> {
    this.stopping = true;
    for (let i = 0; i < this.loops.length; i += 1) {
      this.signal.pulse();
    }
    await Promise.allSettled(this.loops);
    this.loops = [];
    this.stopRenewal.abort();
    await this.renewal;
    if (this.left.size > 0) {
      try {
        await this.lease(this.pool, [...this.left], 0);
      } catch (err) {
        logger.warn(`Giving back the leases of slow outbox messages in ${this.contextName} failed: ${err instanceof Error ? err.message : String(err)}`);
      }
    }
  }

  /** Keeps other processes from claiming the messages that finish on their own, with one statement for all of them. */
  private async renewLeases(signal: AbortSignal): Promise<void> {
    for (;;) {
      try {
        await delay(LEASE_INTERVAL_MS, undefined, { ref: false, signal });
      } catch {
        return; // stopped
      }
      if (this.left.size === 0) {
        continue;
      }
      try {
        await this.lease(this.pool, [...this.left]);
      } catch (err) {
        logger.warn(`Renewing the leases of slow outbox messages in ${this.contextName} failed: ${err instanceof Error ? err.message : String(err)}`);
      }
    }
  }

  private async runLoop(): Promise<void> {
    await delay(50);
    while (!this.stopping) {
      try {
        await this.processPending();
      } catch (err) {
        logger.error(`Outbox processing failed for ${this.contextName}: ${err instanceof Error ? err.message : String(err)}`);
      }
      // The workers share the purge schedule: whichever comes by first when it is due runs it.
      if (Date.now() >= this.nextPurge) {
        this.nextPurge = Date.now() + RETENTION_INTERVAL_MS;
        try {
          const purged = await this.purgeExpired();
          if (purged > 0) {
            logger.info(`Purged ${purged} expired outbox and inbox messages for ${this.contextName}`);
          }
        } catch (err) {
          logger.error(`Purging expired messages failed for ${this.contextName}: ${err instanceof Error ? err.message : String(err)}`);
        }
      }
      if (this.stopping) {
        break;
      }
      await this.signal.waitForSignalOrTimeout(ModuleOutboxProcessor.FALLBACK_POLL_MS);
    }
  }

  /** Deletes processed outbox messages and inbox records older than `retentionDays`, in batches. */
  public async purgeExpired(): Promise<number> {
    const retentionDays = this.options.retentionDays ?? 0;
    if (retentionDays <= 0) {
      return 0;
    }
    let purged = 0;
    for (const sql of [
      purgeSql(`${this.schemaName}.outbox_messages`, `${this.schemaName}.outbox_message_consumers`, "outbox_message_id"),
      purgeSql(`${this.schemaName}.inbox_messages`, `${this.schemaName}.inbox_message_consumers`, "inbox_message_id"),
    ]) {
      for (;;) {
        const res = await this.pool.query<{ deleted: number }>(sql, [retentionDays]);
        const deleted = Number(res.rows[0]?.deleted ?? 0);
        purged += deleted;
        if (deleted < RETENTION_BATCH_SIZE) {
          break;
        }
      }
    }
    return purged;
  }

  /**
   * Dispatches batches until one comes back short: nothing else was due when it was claimed. Messages written
   * meanwhile pulse the wakeup signal, so the loop comes straight back without a poll that finds nothing.
   */
  public async processPending(): Promise<void> {
    while (!this.stopping && (await this.processBatch()) === ModuleOutboxProcessor.BATCH_SIZE) {
      // keep draining
    }
  }

  /** Claims and dispatches one batch; returns how many messages it claimed. */
  public async processBatch(): Promise<number> {
    const client = await this.pool.connect();
    this.activityTracker.enterBatch();
    try {
      await client.query("BEGIN");
      // Several instances can poll together: SKIP LOCKED hands each one a disjoint batch.
      const res = await client.query<OutboxRow>(
        `SELECT id, type, content::text AS content, trace_parent, occurred_on_utc, attempt_count
         FROM ${this.schemaName}.outbox_messages
         WHERE processed_on_utc IS NULL
           AND attempt_count < $2
           AND (next_attempt_on_utc IS NULL OR next_attempt_on_utc <= now())
         ORDER BY occurred_on_utc
         LIMIT $1
         FOR UPDATE SKIP LOCKED`,
        [ModuleOutboxProcessor.BATCH_SIZE, this.options.maxAttempts],
      );
      // A full batch means more is probably waiting: one more idle worker joins before this one dispatches.
      if (res.rows.length === ModuleOutboxProcessor.BATCH_SIZE) {
        this.signal.wakeOne();
      }

      const handledBefore = await this.handledBefore(client, res.rows);
      const { outcomes, leftIds } = await this.dispatchAll(res.rows, handledBefore);
      await this.completeBatch(client, outcomes);
      if (leftIds.length > 0) {
        await this.lease(client, leftIds);
      }

      await client.query("COMMIT");
      return res.rows.length;
    } catch (err) {
      await client.query("ROLLBACK").catch(() => undefined);
      throw err;
    } finally {
      client.release();
      this.activityTracker.exitBatch();
    }
  }

  /** This module's failed messages in the order of `listFailedOutboxMessages`. */
  public async listFailed(): Promise<FailedOutboxMessage[]> {
    const { maxAttempts } = this.options;
    const res = await this.pool.query<{
      id: string;
      type: string;
      occurred_on_utc: Date;
      attempt_count: number;
      next_attempt_on_utc: Date | null;
      error: string;
    }>(
      `SELECT id, type, occurred_on_utc, attempt_count, next_attempt_on_utc, coalesce(error, '') AS error
       FROM ${this.schemaName}.outbox_messages
       WHERE processed_on_utc IS NULL AND attempt_count > 0
       ORDER BY (attempt_count >= $1) DESC, occurred_on_utc DESC, id DESC
       LIMIT $2`,
      [maxAttempts, MAX_FAILED_LISTED],
    );
    return res.rows.map((row) => {
      const isParked = row.attempt_count >= maxAttempts;
      return {
        id: row.id,
        module: this.moduleName,
        type: row.type,
        occurredOnUtc: toIsoUtc(row.occurred_on_utc),
        attempts: row.attempt_count,
        isParked,
        nextAttemptOnUtc: isParked || row.next_attempt_on_utc === null ? null : toIsoUtc(row.next_attempt_on_utc),
        error: row.error,
      };
    });
  }

  /** Makes a failed message due now and wakes a worker; false when it is processed, has not failed or is unknown. */
  public async retryFailed(messageId: string): Promise<boolean> {
    // The attempt count stays above zero, so the handlers that already ran are still skipped.
    const res = await this.pool.query(
      `UPDATE ${this.schemaName}.outbox_messages
       SET attempt_count = LEAST(1, $2 - 1), next_attempt_on_utc = NULL
       WHERE id = $1 AND processed_on_utc IS NULL AND attempt_count > 0`,
      [messageId, this.options.maxAttempts],
    );
    if (res.rowCount === 0) {
      return false;
    }
    this.signal.pulse();
    return true;
  }

  /**
   * The handlers an earlier attempt already ran, per message. Only a retried message can have any: each handler is
   * recorded once it succeeds.
   */
  private async handledBefore(client: PgPoolClient, rows: readonly OutboxRow[]): Promise<ReadonlyMap<string, ReadonlySet<string>>> {
    const handled = new Map<string, Set<string>>();
    const retried = rows.filter((row) => row.attempt_count > 0).map((row) => row.id);
    if (retried.length === 0) {
      return handled;
    }
    const res = await client.query<{ outbox_message_id: string; name: string }>(
      `SELECT outbox_message_id, name FROM ${this.schemaName}.outbox_message_consumers
       WHERE outbox_message_id = ANY($1::uuid[])`,
      [retried],
    );
    for (const row of res.rows) {
      const names = handled.get(row.outbox_message_id) ?? new Set<string>();
      names.add(row.name);
      handled.set(row.outbox_message_id, names);
    }
    return handled;
  }

  /**
   * Starts the messages in claim order with at most `dispatchConcurrency` of them in flight, so 1 finishes each
   * message before it starts the next.
   */
  private async dispatchAll(
    rows: readonly OutboxRow[],
    handledBefore: ReadonlyMap<string, ReadonlySet<string>>,
  ): Promise<{ readonly outcomes: readonly DispatchOutcome[]; readonly leftIds: readonly string[] }> {
    const outcomes: DispatchOutcome[] = [];
    const leftIds: string[] = [];
    let next = 0;
    const lane = async (): Promise<void> => {
      while (next < rows.length) {
        const row = rows[next]!;
        next += 1;
        const outcome = await this.dispatchOrLeave(row, handledBefore.get(row.id));
        if (outcome === null) {
          leftIds.push(row.id);
        } else {
          outcomes.push(outcome);
        }
      }
    };
    const lanes = Math.min(rows.length, Math.max(1, this.options.dispatchConcurrency ?? 1));
    await Promise.all(Array.from({ length: lanes }, lane));
    return { outcomes, leftIds };
  }

  /**
   * Dispatches one message and waits for it, but not longer than its patience. A message that takes longer keeps
   * running and writes its own outcome; this returns null. With a `dispatchConcurrency` of 1 the messages are
   * handled in order, so the next one always waits.
   */
  private async dispatchOrLeave(row: OutboxRow, handledBefore: ReadonlySet<string> | undefined): Promise<DispatchOutcome | null> {
    if (this.left.has(row.id)) {
      // Its lease ended because it could not be renewed, but this process still handles it.
      return null;
    }
    const dispatched = this.dispatch(row, handledBefore);
    if ((this.options.dispatchConcurrency ?? 1) <= 1) {
      return dispatched;
    }
    const outcome = await settledWithin(dispatched, this.left.size > 0 ? SHORT_PATIENCE_MS : PATIENCE_MS);
    if (outcome !== null || this.left.size >= MAX_LEFT) {
      return outcome ?? dispatched;
    }
    if (this.left.size === 0) {
      logger.warn(`Outbox message ${row.id} (${row.type}) in ${this.contextName} is slow; the outbox continues without waiting for it`);
    }
    void this.finishLeft(row, dispatched);
    return null;
  }

  /**
   * Waits for a message that no batch waits for and writes its outcome. If the write fails, the message is dispatched
   * again when its lease ends.
   */
  private async finishLeft(row: OutboxRow, dispatched: Promise<DispatchOutcome>): Promise<void> {
    this.left.add(row.id);
    this.activityTracker.enterBatch();
    try {
      const outcome = await dispatched;
      if (this.stopping && outcome.error !== null) {
        return; // It failed because the process stops, and `stop` has made it due.
      }
      await this.completeLeft(outcome);
    } catch (err) {
      if (!this.stopping) {
        logger.error(`Writing the outcome of slow outbox message ${row.id} in ${this.contextName} failed: ${err instanceof Error ? err.message : String(err)}`);
      }
    } finally {
      this.left.delete(row.id);
      this.activityTracker.exitBatch();
    }
  }

  private async completeLeft(outcome: DispatchOutcome): Promise<void> {
    const client = await this.pool.connect();
    try {
      await client.query("BEGIN");
      // The batch that claimed the message may still hold its row. The update waits for that commit.
      await this.completeBatch(client, [outcome]);
      await client.query("COMMIT");
    } catch (err) {
      await client.query("ROLLBACK").catch(() => undefined);
      throw err;
    } finally {
      client.release();
    }
  }

  /** Skips a message that a batch or its own outcome is writing at this moment: both set what comes next. */
  private async lease(db: PgPool | PgPoolClient, ids: readonly string[], seconds = LEASE_SECONDS): Promise<void> {
    await db.query(
      `UPDATE ${this.schemaName}.outbox_messages
       SET next_attempt_on_utc = clock_timestamp() + make_interval(secs => $2)
       WHERE id IN (
         SELECT id FROM ${this.schemaName}.outbox_messages
         WHERE id = ANY($1::uuid[]) AND processed_on_utc IS NULL
         FOR UPDATE SKIP LOCKED)`,
      [ids, seconds],
    );
  }

  /**
   * The batch commits or rolls back as one transaction, so what its messages have to write back (the handlers that
   * ran, the messages that are done) is written once at the end instead of after every message.
   */
  private async completeBatch(client: PgPoolClient, outcomes: readonly DispatchOutcome[]): Promise<void> {
    const handledIds: string[] = [];
    const handlerNames: string[] = [];
    const processedIds: string[] = [];
    for (const { row, handlersThatRan, error } of outcomes) {
      for (const name of handlersThatRan) {
        handledIds.push(row.id);
        handlerNames.push(name);
      }
      if (error === null) {
        processedIds.push(row.id);
        continue;
      }
      metrics.add(MetricNames.outboxFailed, 1, { context: this.contextName });
      const { attempts, delaySeconds } = nextOutboxAttempt(
        row.attempt_count,
        (Date.now() - row.occurred_on_utc.getTime()) / 1000,
        this.options.retryDelaySeconds,
      );
      if (attempts >= this.options.maxAttempts) {
        metrics.add(MetricNames.outboxParked, 1, { context: this.contextName });
      }
      this.logFailure(row, attempts, delaySeconds, error);
      await client.query(
        `UPDATE ${this.schemaName}.outbox_messages
         SET attempt_count = $2, error = $3, next_attempt_on_utc = clock_timestamp() + make_interval(secs => $4)
         WHERE id = $1`,
        [row.id, attempts, error, delaySeconds],
      );
    }
    if (processedIds.length > 0) {
      metrics.add(MetricNames.outboxDispatched, processedIds.length, { context: this.contextName });
    }
    if (processedIds.length > 0 || handledIds.length > 0) {
      await client.query(
        `WITH handled AS (
           INSERT INTO ${this.schemaName}.outbox_message_consumers (outbox_message_id, name)
           SELECT * FROM unnest($1::uuid[], $2::text[])
           ON CONFLICT (outbox_message_id, name) DO NOTHING
         )
         UPDATE ${this.schemaName}.outbox_messages
         SET processed_on_utc = now(), error = NULL, next_attempt_on_utc = NULL
         WHERE id = ANY($3::uuid[])`,
        [handledIds, handlerNames, processedIds],
      );
    }
  }

  private async dispatch(row: OutboxRow, handledBefore: ReadonlySet<string> | undefined): Promise<DispatchOutcome> {
    const handlersThatRan: string[] = [];
    try {
      await runWithSpan(
        `outbox.dispatch ${this.contextName}`,
        "PRODUCER",
        {
          "messaging.outbox.context": this.contextName,
          "messaging.message.id": row.id,
          "messaging.domain_event.type": row.type,
        },
        async () => {
          const domainEvent = this.serializer.deserialize(row.type, row.content);
          for (const handler of this.handlersByEventType.get(domainEvent.eventType) ?? []) {
            if (handledBefore?.has(handler.handlerName)) {
              continue;
            }
            await handler.handle(domainEvent);
            handlersThatRan.push(handler.handlerName);
          }
        },
        row.trace_parent,
      );
      return { row, handlersThatRan, error: null };
    } catch (err) {
      return { row, handlersThatRan, error: (err instanceof Error ? err.message : String(err)).slice(0, 1900) };
    }
  }

  private logFailure(row: OutboxRow, attempts: number, delaySeconds: number, errorMessage: string): void {
    if (attempts >= this.options.maxAttempts) {
      logger.error(`Outbox message ${row.id} (${row.type}) in ${this.contextName} exhausted ${attempts} attempts and stays parked: ${errorMessage}`);
      return;
    }
    logger.warn(`Outbox message ${row.id} (${row.type}) in ${this.contextName} failed attempt ${attempts}; retrying in ${delaySeconds.toFixed(1)}s: ${errorMessage}`);
  }
}
