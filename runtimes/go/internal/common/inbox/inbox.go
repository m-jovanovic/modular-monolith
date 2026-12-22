// Package inbox makes integration event handlers idempotent per subscription.
package inbox

import (
	"context"
	"encoding/json"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
)

// Handle runs work once per (event, consumer) inside the consumer module's transaction.
//
// It claims the delivery first: the insert into inbox_message_consumers either adds the row or, if it
// already exists, adds none, and the duplicate is skipped. The primary key is the lock: a concurrent
// duplicate blocks on it until the first transaction commits (then skips) or rolls back (then runs).
// The same statement records the inbox message when the claim is new. Both commit with the handler's writes.
func Handle(
	ctx context.Context,
	pool *pgxpool.Pool,
	schema string,
	consumer string,
	evt eventbus.IntegrationEvent,
	work func(ctx context.Context, tx pgx.Tx) error,
) error {
	claim := `WITH claim AS (
			INSERT INTO ` + common.QualifiedTable(schema, "inbox_message_consumers") + ` (inbox_message_id, name)
			VALUES ($1, $2)
			ON CONFLICT DO NOTHING
			RETURNING inbox_message_id
		), record AS (
			INSERT INTO ` + common.QualifiedTable(schema, "inbox_messages") + ` (id, type, content, occurred_on_utc, processed_on_utc)
			SELECT inbox_message_id, $3::text, $4::jsonb, $5::timestamptz, now() FROM claim
			ON CONFLICT (id) DO NOTHING
		)
		SELECT EXISTS (SELECT 1 FROM claim)`
	payload, err := json.Marshal(evt)
	if err != nil {
		return err
	}
	topic := eventbus.BuildTopicName(evt.EventTypeName())

	return common.ExecuteWithNewTx(ctx, pool, func(txCtx context.Context, tx pgx.Tx) error {
		var claimed bool
		if err := tx.QueryRow(txCtx, claim, evt.EventID(), consumer, topic, payload, evt.OccurredOnUTC()).Scan(&claimed); err != nil {
			return err
		}
		if !claimed {
			return nil
		}
		return work(txCtx, tx)
	})
}

// Subscribe registers a typed integration event handler whose deliveries go through Handle.
func Subscribe[E eventbus.IntegrationEvent](
	subs *eventbus.Subscriptions,
	pool *pgxpool.Pool,
	schema string,
	consumer string,
	handlerName string,
	handle func(ctx context.Context, tx pgx.Tx, evt E) error,
) {
	eventbus.Subscribe(subs, consumer, handlerName, func(ctx context.Context, evt E) error {
		return Handle(ctx, pool, schema, consumer, evt, func(txCtx context.Context, tx pgx.Tx) error {
			return handle(txCtx, tx, evt)
		})
	})
}
