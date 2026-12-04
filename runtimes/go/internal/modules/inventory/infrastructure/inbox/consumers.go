package inbox

import (
	"context"
	"fmt"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	catie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/integrationevents"
	invapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application"
	ordie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/integrationevents"
	shpie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/integrationevents"
)

func RegisterConsumers(registry *eventbus.TopicSubscriptionRegistry, pool *pgxpool.Pool, svc *invapp.Service) {
	registry.Subscribe(
		catie.EventNameProductPublished,
		"inventory.product-published",
		"ProductPublishedIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(catie.ProductPublishedIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, Queries, "inventory.product-published", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnProductPublished(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		catie.EventNameProductDiscontinued,
		"inventory.product-discontinued",
		"ProductDiscontinuedIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(catie.ProductDiscontinuedIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, Queries, "inventory.product-discontinued", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnProductDiscontinued(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		ordie.EventNameOrderPlaced,
		"inventory.order-placed",
		"OrderPlacedIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(ordie.OrderPlacedIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, Queries, "inventory.order-placed", evt, func(txCtx context.Context, tx pgx.Tx) error {
				if _, err := tx.Exec(txCtx, "SELECT pg_advisory_xact_lock(hashtextextended($1::uuid::text, 0))", typed.OrderID); err != nil {
					return err
				}
				var cancelled bool
				if err := tx.QueryRow(txCtx, "SELECT EXISTS(SELECT 1 FROM inventory.cancelled_orders WHERE order_id = $1)", typed.OrderID).Scan(&cancelled); err != nil || cancelled {
					return err
				}
				return svc.OnOrderPlaced(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		ordie.EventNameOrderCancelled,
		"inventory.order-cancelled",
		"OrderCancelledIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(ordie.OrderCancelledIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, Queries, "inventory.order-cancelled", evt, func(txCtx context.Context, tx pgx.Tx) error {
				if _, err := tx.Exec(txCtx, "SELECT pg_advisory_xact_lock(hashtextextended($1::uuid::text, 0))", typed.OrderID); err != nil {
					return err
				}
				if _, err := tx.Exec(txCtx, "INSERT INTO inventory.cancelled_orders (order_id) VALUES ($1) ON CONFLICT DO NOTHING", typed.OrderID); err != nil {
					return err
				}
				return svc.OnOrderCancelled(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		shpie.EventNameShipmentDispatched,
		"inventory.shipment-dispatched",
		"ShipmentDispatchedIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(shpie.ShipmentDispatchedIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, Queries, "inventory.shipment-dispatched", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnShipmentDispatched(txCtx, typed)
			})
		},
	)
}
