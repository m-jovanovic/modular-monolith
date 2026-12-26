import { type PgPool, runInSchemaTransaction } from "../database.js";
import { buildTopicName, type IIntegrationEvent, type IIntegrationEventHandler, serializeIntegrationEvent } from "../event-bus/events.js";
import { toIsoUtc } from "../timestamps.js";
import type { EventBusSubscriptions } from "../event-bus/subscriptions.js";
import { runWithSpan } from "../telemetry.js";

const VALID_SCHEMA_REGEX = /^[a-z][a-z0-9_]*$/;

/**
 * Wraps a handler so it runs once per (event, consumer) inside the consumer module's transaction.
 *
 * It claims the delivery first: the insert into inbox_message_consumers either adds the row or, if it
 * already exists, affects none, and the duplicate is skipped. The primary key is the lock: a concurrent
 * duplicate blocks on it until the first transaction commits (then skips) or rolls back (then runs).
 * The same statement records the inbox message when the claim is new. Both commit with the handler's writes.
 */
export function createIdempotentIntegrationEventHandler<TEvent extends IIntegrationEvent>(params: {
  pool: PgPool;
  schemaName: string;
  consumerName: string;
  innerHandler: IIntegrationEventHandler<TEvent>;
}): IIntegrationEventHandler<TEvent> {
  const { pool, schemaName, consumerName, innerHandler } = params;
  if (!VALID_SCHEMA_REGEX.test(schemaName)) {
    throw new Error(`Invalid schema name '${schemaName}'.`);
  }

  return {
    handlerTypeName: innerHandler.handlerTypeName,
    async handle(integrationEvent: TEvent): Promise<void> {
      await runWithSpan(
        `inbox.consume ${innerHandler.handlerTypeName}`,
        "CONSUMER",
        { "messaging.inbox.consumer": consumerName, "messaging.message.id": integrationEvent.id },
        () =>
          runInSchemaTransaction(pool, schemaName, async (tx) => {
            const claim = await tx.client.query(
              `WITH claim AS (
                 INSERT INTO ${schemaName}.inbox_message_consumers (inbox_message_id, name)
                 VALUES ($1, $2)
                 ON CONFLICT DO NOTHING
                 RETURNING inbox_message_id
               ), record AS (
                 INSERT INTO ${schemaName}.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc)
                 SELECT inbox_message_id, $3::text, $4::jsonb, $5::timestamptz, now() FROM claim
                 ON CONFLICT (id) DO NOTHING
               )
               SELECT inbox_message_id FROM claim`,
              [
                integrationEvent.id,
                consumerName,
                buildTopicName(integrationEvent.eventTypeName),
                serializeIntegrationEvent(integrationEvent),
                toIsoUtc(integrationEvent.occurredOnUtc),
              ],
            );
            if (claim.rows.length === 0) {
              return;
            }
            await innerHandler.handle(integrationEvent);
          }),
      );
    },
  };
}

/** Subscribes a handler whose deliveries go through the module's inbox. */
export function subscribeIdempotent<TEvent extends IIntegrationEvent>(
  subscriptions: EventBusSubscriptions,
  params: {
    pool: PgPool;
    schemaName: string;
    eventTypeName: TEvent["eventTypeName"];
    name: string;
    handler: IIntegrationEventHandler<TEvent>;
  },
): void {
  subscriptions.subscribe<TEvent>({
    eventTypeName: params.eventTypeName,
    name: params.name,
    handler: createIdempotentIntegrationEventHandler<TEvent>({
      pool: params.pool,
      schemaName: params.schemaName,
      consumerName: params.name,
      innerHandler: params.handler,
    }),
  });
}
