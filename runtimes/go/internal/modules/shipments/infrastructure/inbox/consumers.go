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
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, Queries, "shipments.order-stock-reserved", evt, func(txCtx context.Context, _ pgx.Tx) error {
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
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, Queries, "shipments.order-cancelled", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnOrderCancelled(txCtx, typed)
			})
		},
	)
}
