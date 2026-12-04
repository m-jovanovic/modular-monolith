import { setTimeout as delay } from "node:timers/promises";
import {
  outboxDelivery,
  type DomainEventHandler,
  getCurrentTraceParent,
  runWithSpan,
} from "../application/index.js";
import type { Entity, IDomainEvent } from "../domain/index.js";
import type { PgPool, SchemaTransactionContext } from "./database.js";

const VALID_SCHEMA_REGEX = /^[a-z][a-z0-9_]*$/;

export class OutboxWakeupSignal {
  private pendingPulse = false;
  private waiter: (() => void) | null = null;

  public pulse(): void {
    if (this.waiter !== null) {
      const resolve = this.waiter;
      this.waiter = null;
      resolve();
      return;
    }
    this.pendingPulse = true;
  }

  public async waitForSignalOrTimeout(fallbackMs: number): Promise<void> {
    if (this.pendingPulse) {
      this.pendingPulse = false;
      return;
    }

    await new Promise<void>((resolve) => {
      const timer = setTimeout(() => {
        if (this.waiter === onWake) {
          this.waiter = null;
        }
        resolve();
      }, fallbackMs);
      timer.unref();

      const onWake = (): void => {
        clearTimeout(timer);
        resolve();
      };

      this.waiter = onWake;
    });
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

function canonicalDomainEventName(name: string): string {
  const unversioned = name.replace(/\.v1$/, "");
  const simple = unversioned.split(".").at(-1) ?? name;
  return simple.endsWith("DomainEvent") ? simple + ".v1" : name;
}

function normalizeEventPayload(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(normalizeEventPayload);
  if (!value || typeof value !== "object" || value instanceof Date) return value;
  return Object.fromEntries(Object.entries(value).map(([key, item]) => [
    key.charAt(0).toLowerCase() + key.slice(1).replace(/_([a-z])/g, (_, ch: string) => ch.toUpperCase()),
    normalizeEventPayload(item),
  ]));
}

export type DomainEventDeserializer = (payload: Record<string, unknown>) => IDomainEvent;

export class OutboxSerializerRegistry {
  private readonly deserializers = new Map<string, DomainEventDeserializer>();

  public register(eventType: string, deserializer: DomainEventDeserializer): void {
    this.deserializers.set(canonicalDomainEventName(eventType), deserializer);
  }

  public deserialize(eventType: string, rawContent: unknown, row?: { id: string; occurred_on_utc: Date }): IDomainEvent {
    const deserializer = this.deserializers.get(canonicalDomainEventName(eventType));
    if (!deserializer) {
      throw new Error(`Unregistered domain event type '${eventType}'.`);
    }
    const parsed =
      typeof rawContent === "string"
        ? (JSON.parse(rawContent) as Record<string, unknown>)
        : (rawContent as Record<string, unknown>);
    return deserializer({ id: row?.id, occurredOnUtc: row?.occurred_on_utc, ...(normalizeEventPayload(parsed) as Record<string, unknown>) });
  }
}

export async function insertOutboxMessages(
  tx: SchemaTransactionContext,
  schemaName: string,
  entities: readonly Entity[],
  wakeupSignal: OutboxWakeupSignal,
): Promise<number> {
  if (!VALID_SCHEMA_REGEX.test(schemaName)) {
    throw new Error(`Invalid schema name '${schemaName}'.`);
  }

  const events: IDomainEvent[] = [];
  for (const entity of entities) {
    const pulled = entity.pullDomainEvents();
    for (const ev of pulled) {
      events.push(ev);
    }
  }

  if (events.length === 0) {
    return 0;
  }

  const traceParent = getCurrentTraceParent();
  for (const ev of events) {
    await tx.client.query(
      `INSERT INTO ${schemaName}.outbox_messages (id, type, content, trace_parent, occurred_on_utc)
       VALUES ($1, $2, $3::jsonb, $4, $5)`,
      [ev.id, canonicalDomainEventName(ev.eventType), JSON.stringify(ev), traceParent, ev.occurredOnUtc],
    );
  }

  tx.onAfterCommit(() => {
    wakeupSignal.pulse();
  });

  return events.length;
}

interface OutboxRow {
  readonly id: string;
  readonly type: string;
  readonly content: unknown;
  readonly trace_parent: string | null;
  readonly occurred_on_utc: Date;
}

export class ModuleOutboxProcessor {
  private static readonly BATCH_SIZE = 25;
  private static readonly FALLBACK_POLL_MS = 2000;

  private readonly pool: PgPool;
  private readonly schemaName: string;
  private readonly contextName: string;
  private readonly signal: OutboxWakeupSignal;
  private readonly serializer: OutboxSerializerRegistry;
  private readonly activityTracker: OutboxActivityTracker;
  private readonly handlersByEventType: ReadonlyMap<string, readonly DomainEventHandler[]>;
  private loopPromise: Promise<void> | null = null;
  private stopping = false;

  public constructor(params: {
    pool: PgPool;
    schemaName: string;
    contextName: string;
    signal: OutboxWakeupSignal;
    serializer: OutboxSerializerRegistry;
    activityTracker: OutboxActivityTracker;
    handlers: readonly DomainEventHandler[];
  }) {
    if (!VALID_SCHEMA_REGEX.test(params.schemaName)) {
      throw new Error(`Invalid schema name '${params.schemaName}'.`);
    }
    this.pool = params.pool;
    this.schemaName = params.schemaName;
    this.contextName = params.contextName;
    this.signal = params.signal;
    this.serializer = params.serializer;
    this.activityTracker = params.activityTracker;

    const grouped = new Map<string, DomainEventHandler[]>();
    for (const h of params.handlers) {
      const list = grouped.get(h.eventType) ?? [];
      list.push(h);
      grouped.set(h.eventType, list);
    }
    this.handlersByEventType = grouped;
  }

  public start(): void {
    if (this.loopPromise !== null) {
      return;
    }
    this.stopping = false;
    this.loopPromise = this.runLoop();
  }

  public async stop(): Promise<void> {
    this.stopping = true;
    this.signal.pulse();
    if (this.loopPromise) {
      await Promise.allSettled([this.loopPromise]);
      this.loopPromise = null;
    }
  }

  private async runLoop(): Promise<void> {
    await delay(50);

    while (!this.stopping) {
      try {
        await this.processPending();
      } catch {
        // Retry on next poll cycle
      }

      if (this.stopping) {
        break;
      }
      await this.signal.waitForSignalOrTimeout(ModuleOutboxProcessor.FALLBACK_POLL_MS);
    }
  }

  public async processPending(): Promise<void> {
    const deferred = new Set<string>();
    let attempted: number;
    do {
      const previousFailures = deferred.size;
      const delivered = await this.processBatch(deferred);
      attempted = delivered + deferred.size - previousFailures;
    } while (attempted === ModuleOutboxProcessor.BATCH_SIZE && !this.stopping);
  }

  public async processBatch(deferred: Set<string> = new Set()): Promise<number> {
    const client = await this.pool.connect();
    this.activityTracker.enterBatch();
    try {
      await client.query("BEGIN");
      const res = await client.query<OutboxRow>(
        `SELECT id, type, content, trace_parent, occurred_on_utc
         FROM ${this.schemaName}.outbox_messages
         WHERE (processed_on_utc IS NULL OR error IS NOT NULL) AND id <> ALL($2::uuid[])
         ORDER BY (error IS NOT NULL), occurred_on_utc, id
         LIMIT $1
         FOR UPDATE SKIP LOCKED`,
        [ModuleOutboxProcessor.BATCH_SIZE, [...deferred]],
      );

      if (res.rows.length === 0) {
        await client.query("COMMIT");
        return 0;
      }

      let delivered = 0;
      for (const row of res.rows) {
        let errorMessage: string | null = null;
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
              const domainEvent = this.serializer.deserialize(row.type, row.content, row);
              const handlers = this.handlersByEventType.get(domainEvent.eventType) ?? [];

              for (const handler of handlers) {
                const alreadyHandled = await client.query(
                  `SELECT 1 FROM ${this.schemaName}.outbox_message_consumers
                   WHERE outbox_message_id = $1 AND name = $2`,
                  [row.id, handler.handlerName],
                );
                if (alreadyHandled.rowCount && alreadyHandled.rowCount > 0) {
                  continue;
                }

                await outboxDelivery.run(true, () => handler.handle(domainEvent));
                await client.query(
                  `INSERT INTO ${this.schemaName}.outbox_message_consumers (outbox_message_id, name)
                   VALUES ($1, $2)
                   ON CONFLICT (outbox_message_id, name) DO NOTHING`,
                  [row.id, handler.handlerName],
                );
              }
            },
            row.trace_parent,
          );
        } catch (err) {
          errorMessage = (err instanceof Error ? err.message : String(err)).slice(0, 2000);
        }

        if (errorMessage === null) {
          delivered++;
        } else {
          deferred.add(row.id);
        }
        await client.query(
          `UPDATE ${this.schemaName}.outbox_messages
           SET processed_on_utc = CASE WHEN $2::text IS NULL THEN now() END, error = $2
           WHERE id = $1`,
          [row.id, errorMessage],
        );
      }

      await client.query("COMMIT");
      return delivered;
    } catch (err) {
      try {
        await client.query("ROLLBACK");
      } catch {
        // Ignore rollback failure
      }
      throw err;
    } finally {
      client.release();
      this.activityTracker.exitBatch();
    }
  }
}
