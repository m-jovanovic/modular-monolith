package database

import "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"

// OutboxQueries holds the outbox SQL for the shipments schema.
var OutboxQueries = infrastructure.OutboxSQL{
	InsertMessageSQL: `
		INSERT INTO shipments.outbox_messages (id, type, content, trace_parent, occurred_on_utc, processed_on_utc, error)
		VALUES ($1, $2, $3, $4, $5, NULL, NULL)`,
	FetchPendingSQL: `
		SELECT id, type, content, trace_parent, occurred_on_utc
		FROM shipments.outbox_messages
		WHERE (processed_on_utc IS NULL OR error IS NOT NULL) AND id <> ALL($2::uuid[])
		ORDER BY occurred_on_utc ASC
		LIMIT $1
		FOR UPDATE SKIP LOCKED`,
	FetchConsumersSQL: `
		SELECT name
		FROM shipments.outbox_message_consumers
		WHERE outbox_message_id = $1`,
	InsertConsumerSQL: `
		INSERT INTO shipments.outbox_message_consumers (outbox_message_id, name)
		VALUES ($1, $2)
		ON CONFLICT DO NOTHING`,
	MarkProcessedSQL: `
		UPDATE shipments.outbox_messages
		SET processed_on_utc = $1, error = $2
		WHERE id = $3`,
	CountUnprocessedSQL: `
		SELECT COUNT(*)
		FROM shipments.outbox_messages
		WHERE processed_on_utc IS NULL`,
}

// InboxQueries holds the inbox SQL for the shipments schema.
var InboxQueries = infrastructure.InboxSQL{
	CheckConsumerExistsSQL: `
		SELECT EXISTS (
			SELECT 1
			FROM shipments.inbox_message_consumers
			WHERE inbox_message_id = $1 AND (name = $2 OR name = $3 OR name LIKE '%.' || $3)
		)`,
	InsertInboxMessageSQL: `
		INSERT INTO shipments.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc)
		VALUES ($1, $2, $3, $4, $5)
		ON CONFLICT (id) DO NOTHING`,
	InsertInboxConsumerSQL: `
		INSERT INTO shipments.inbox_message_consumers (inbox_message_id, name)
		VALUES ($1, $2)`,
}
