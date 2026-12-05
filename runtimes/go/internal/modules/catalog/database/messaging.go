package database

import "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"

// OutboxQueries holds the outbox SQL for the catalog schema.
var OutboxQueries = infrastructure.OutboxSQL{
	InsertMessageSQL: `
		INSERT INTO catalog.outbox_messages (id, type, content, trace_parent, occurred_on_utc, processed_on_utc, error)
		VALUES ($1, $2, $3, $4, $5, NULL, NULL)`,
	FetchPendingSQL: `
		SELECT id, type, content, trace_parent, occurred_on_utc
		FROM catalog.outbox_messages
		WHERE (processed_on_utc IS NULL OR error IS NOT NULL) AND id <> ALL($2::uuid[])
		ORDER BY occurred_on_utc ASC
		LIMIT $1
		FOR UPDATE SKIP LOCKED`,
	FetchConsumersSQL: `
		SELECT name
		FROM catalog.outbox_message_consumers
		WHERE outbox_message_id = $1`,
	InsertConsumerSQL: `
		INSERT INTO catalog.outbox_message_consumers (outbox_message_id, name)
		VALUES ($1, $2)
		ON CONFLICT DO NOTHING`,
	MarkProcessedSQL: `
		UPDATE catalog.outbox_messages
		SET processed_on_utc = $1, error = $2
		WHERE id = $3`,
	CountUnprocessedSQL: `
		SELECT COUNT(*)
		FROM catalog.outbox_messages
		WHERE processed_on_utc IS NULL`,
}
