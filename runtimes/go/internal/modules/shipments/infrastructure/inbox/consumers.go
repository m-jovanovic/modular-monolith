package inbox

import (
	"context"
	"fmt"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	invie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/integrationevents"
	ordie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/integrationevents"
	shpapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application"
)

func RegisterConsumers(registry *eventbus.TopicSubscriptionRegistry, pool *pgxpool.Pool, svc *shpapp.Service) {
	registry.Subscribe(
		invie.EventNameOrderStockReserved,
		"shipments.order-stock-reserved",
		"OrderStockReservedIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(invie.OrderStockReservedIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, Queries, "shipments.order-stock-reserved", evt, func(txCtx context.Context, tx pgx.Tx) error {
				if _, err := tx.Exec(txCtx, "SELECT pg_advisory_xact_lock(hashtextextended($1::uuid::text, 0))", typed.OrderID); err != nil {
					return err
				}
				var cancelled bool
				if err := tx.QueryRow(txCtx, "SELECT EXISTS(SELECT 1 FROM shipments.cancelled_orders WHERE order_id = $1)", typed.OrderID).Scan(&cancelled); err != nil || cancelled {
					return err
				}
				return svc.OnOrderStockReserved(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		ordie.EventNameOrderCancelled,
		"shipments.order-cancelled",
		"OrderCancelledIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(ordie.OrderCancelledIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, Queries, "shipments.order-cancelled", evt, func(txCtx context.Context, tx pgx.Tx) error {
				if _, err := tx.Exec(txCtx, "SELECT pg_advisory_xact_lock(hashtextextended($1::uuid::text, 0))", typed.OrderID); err != nil {
					return err
				}
				if _, err := tx.Exec(txCtx, "INSERT INTO shipments.cancelled_orders (order_id) VALUES ($1) ON CONFLICT DO NOTHING", typed.OrderID); err != nil {
					return err
				}
				return svc.OnOrderCancelled(txCtx, typed)
			})
		},
	)
}
