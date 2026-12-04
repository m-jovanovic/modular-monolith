import {
  type IIntegrationEvent,
  type IIntegrationEventHandler,
  runWithSpan,
} from "../application/index.js";
import { type PgPool, runInSchemaTransaction } from "./database.js";

const VALID_SCHEMA_REGEX = /^[a-z][a-z0-9_]*$/;

export function createIdempotentIntegrationEventHandler<TEvent extends IIntegrationEvent>(params: {
  pool: PgPool;
  schemaName: string;
  subscriptionName?: string;
  innerHandler: IIntegrationEventHandler<TEvent>;
}): IIntegrationEventHandler<TEvent> {
  const { pool, schemaName, innerHandler } = params;
  if (!VALID_SCHEMA_REGEX.test(schemaName)) {
    throw new Error(`Invalid schema name '${schemaName}'.`);
  }

  const consumerName = params.subscriptionName ?? innerHandler.handlerTypeName;

  return {
    handlerTypeName: innerHandler.handlerTypeName,
    async handle(integrationEvent: TEvent): Promise<void> {
      await runWithSpan(
        `inbox.consume ${innerHandler.handlerTypeName}`,
        "CONSUMER",
        {
          "messaging.inbox.consumer": consumerName,
          "messaging.message.id": integrationEvent.id,
        },
        async () => {
          await runInSchemaTransaction(pool, schemaName, async (tx) => {
            await tx.client.query(
              "SELECT pg_advisory_xact_lock(hashtext($1), hashtext($2))",
              [consumerName, integrationEvent.id],
            );

            const consumedCheck = await tx.client.query(
              `SELECT 1 FROM ${schemaName}.inbox_message_consumers
               WHERE inbox_message_id = $1 AND (name = $2 OR name = $3 OR name LIKE '%.' || $3)`,
              [integrationEvent.id, consumerName, innerHandler.handlerTypeName],
            );

            if (consumedCheck.rowCount && consumedCheck.rowCount > 0) {
              return;
            }

            await tx.client.query(
              `INSERT INTO ${schemaName}.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc)
               VALUES ($1, $2, $3::jsonb, $4, now())
               ON CONFLICT (id) DO NOTHING`,
              [
                integrationEvent.id,
                integrationEvent.eventTypeName,
                JSON.stringify(integrationEvent),
                integrationEvent.occurredOnUtc,
              ],
            );

            const claim = await tx.client.query(
              `INSERT INTO ${schemaName}.inbox_message_consumers (inbox_message_id, name)
               VALUES ($1, $2) ON CONFLICT DO NOTHING`,
              [integrationEvent.id, consumerName],
            );

            if (claim.rowCount === 1) await innerHandler.handle(integrationEvent);
          });
        },
      );
    },
  };
}
