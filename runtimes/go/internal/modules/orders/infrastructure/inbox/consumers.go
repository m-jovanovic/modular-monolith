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
	ordapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application"
	shpie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/integrationevents"
	usersie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/integrationevents"
)

func RegisterConsumers(registry *eventbus.TopicSubscriptionRegistry, pool *pgxpool.Pool, svc *ordapp.Service) {
	registry.Subscribe(
		usersie.EventNameUserRegistered,
		"orders.user-registered",
		"UserRegisteredIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(usersie.UserRegisteredIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, Queries, "orders.user-registered", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnUserRegistered(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		usersie.EventNameUserProfileUpdated,
		"orders.user-profile-updated",
		"UserProfileUpdatedIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(usersie.UserProfileUpdatedIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, Queries, "orders.user-profile-updated", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnUserProfileUpdated(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		invie.EventNameOrderStockReserved,
		"orders.order-stock-reserved",
		"OrderStockReservedIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(invie.OrderStockReservedIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, Queries, "orders.order-stock-reserved", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnOrderStockReserved(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		invie.EventNameOrderStockRejected,
		"orders.order-stock-rejected",
		"OrderStockRejectedIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(invie.OrderStockRejectedIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, Queries, "orders.order-stock-rejected", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnOrderStockRejected(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		shpie.EventNameShipmentDispatched,
		"orders.shipment-dispatched",
		"ShipmentDispatchedIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(shpie.ShipmentDispatchedIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, Queries, "orders.shipment-dispatched", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnShipmentDispatched(txCtx, typed)
			})
		},
	)

	registry.Subscribe(
		shpie.EventNameShipmentDelivered,
		"orders.shipment-delivered",
		"ShipmentDeliveredIntegrationEventHandler",
		func(ctx context.Context, evt application.IntegrationEvent) error {
			typed, ok := evt.(shpie.ShipmentDeliveredIntegrationEvent)
			if !ok {
				return fmt.Errorf("unexpected event type %T", evt)
			}
			return infrastructure.ExecuteIdempotentInbox(ctx, pool, Queries, "orders.shipment-delivered", evt, func(txCtx context.Context, _ pgx.Tx) error {
				return svc.OnShipmentDelivered(txCtx, typed)
			})
		},
	)
}
