package outbox

import (
	"context"

	"github.com/jackc/pgx/v5"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

// SendWithEvents adds the aggregate's domain events to batch, sends the batch inside the module transaction and
// wakes the outbox processor once that commits. Without statements or events there is no round trip.
func SendWithEvents(
	ctx context.Context,
	tx pgx.Tx,
	batch *pgx.Batch,
	schema string,
	aggregate *domain.Aggregate,
	afterCommit func(func()),
	signal *Signal,
) error {
	events := aggregate.DomainEvents()
	if err := QueueEvents(ctx, batch, schema, events); err != nil {
		return err
	}
	if batch.Len() == 0 {
		return nil
	}
	if err := tx.SendBatch(ctx, batch).Close(); err != nil {
		return err
	}
	aggregate.ClearDomainEvents()
	if len(events) > 0 {
		afterCommit(signal.Notify)
	}
	return nil
}
