package infrastructure

import (
	"context"
	"encoding/json"
	"fmt"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
)

// DomainEventHandler wraps a typed domain event handler as an outbox dispatcher.
func DomainEventHandler[E any](handlerName string, handle func(ctx context.Context, evt E) error) DomainEventDispatcher {
	return DomainEventDispatcher{
		HandlerName: handlerName,
		Dispatch: func(ctx context.Context, raw []byte) error {
			var evt E
			if err := json.Unmarshal(raw, &evt); err != nil {
				return err
			}
			return handle(ctx, evt)
		},
	}
}

// SubscribeIdempotent subscribes a typed integration event handler to a topic. Each delivery runs
// inside the consumer module's transaction together with its inbox record, so it is processed once.
func SubscribeIdempotent[E application.IntegrationEvent](
	registry *eventbus.TopicSubscriptionRegistry,
	pool *pgxpool.Pool,
	queries InboxSQL,
	eventName string,
	consumerName string,
	handlerName string,
	handle func(ctx context.Context, tx pgx.Tx, evt E) error,
) {
	registry.Subscribe(eventName, consumerName, handlerName, func(ctx context.Context, evt application.IntegrationEvent) error {
		typed, ok := evt.(E)
		if !ok {
			return fmt.Errorf("unexpected event type %T", evt)
		}
		return ExecuteIdempotentInbox(ctx, pool, queries, consumerName, evt, func(txCtx context.Context, tx pgx.Tx) error {
			return handle(txCtx, tx, typed)
		})
	})
}
