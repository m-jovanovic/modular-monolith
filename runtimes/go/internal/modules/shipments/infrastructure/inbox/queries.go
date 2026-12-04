package inbox

import "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"

var Queries = infrastructure.InboxSQL{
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
