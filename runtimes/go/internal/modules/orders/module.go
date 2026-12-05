// Package orders is the Orders module: customer projection, order placement and the stock saga.
package orders

import (
	"context"
	"net/http"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	catcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/contracts"
	invcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/contracts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/database"
	orddomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/features"
	shpcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/contracts"
	userscontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/contracts"
)

const SchemaName = database.SchemaName

func Migrate(ctx context.Context, pool *pgxpool.Pool) error {
	return database.Migrate(ctx, pool)
}

// Module holds the orders use case handlers and the outbox processor.
type Module struct {
	Outbox *infrastructure.OutboxProcessor

	placeOrder        *features.PlaceOrderHandler
	cancelOrder       *features.CancelOrderHandler
	getOrderByID      *features.GetOrderByIDHandler
	getOrders         *features.GetOrdersHandler
	getOrdersOverview *features.GetOrdersOverviewHandler
}

// New wires the orders handlers, subscribes its integration event handlers and builds its outbox processor.
func New(
	pool *pgxpool.Pool,
	catalog catcontracts.CatalogPublicAPI,
	clock application.Clock,
	eventBus application.EventBus,
	registry *eventbus.TopicSubscriptionRegistry,
	tracer application.SpanRecorder,
) *Module {
	signal := infrastructure.NewOutboxSignal()
	db := database.NewDB(pool, signal)
	inbox := database.InboxQueries

	infrastructure.SubscribeIdempotent(registry, pool, inbox,
		userscontracts.EventNameUserRegistered, "orders.user-registered", "UserRegisteredIntegrationEventHandler",
		features.NewUserRegisteredIntegrationEventHandler(features.NewUpsertCustomerHandler(db, clock)).Handle)
	infrastructure.SubscribeIdempotent(registry, pool, inbox,
		userscontracts.EventNameUserProfileUpdated, "orders.user-profile-updated", "UserProfileUpdatedIntegrationEventHandler",
		features.NewUserProfileUpdatedIntegrationEventHandler(features.NewUpdateCustomerProfileHandler(db)).Handle)
	infrastructure.SubscribeIdempotent(registry, pool, inbox,
		invcontracts.EventNameOrderStockReserved, "orders.order-stock-reserved", "OrderStockReservedIntegrationEventHandler",
		features.NewOrderStockReservedIntegrationEventHandler(features.NewConfirmOrderStockHandler(db, clock)).Handle)
	infrastructure.SubscribeIdempotent(registry, pool, inbox,
		invcontracts.EventNameOrderStockRejected, "orders.order-stock-rejected", "OrderStockRejectedIntegrationEventHandler",
		features.NewOrderStockRejectedIntegrationEventHandler(features.NewRejectOrderStockHandler(db, clock)).Handle)
	infrastructure.SubscribeIdempotent(registry, pool, inbox,
		shpcontracts.EventNameShipmentDispatched, "orders.shipment-dispatched", "ShipmentDispatchedIntegrationEventHandler",
		features.NewShipmentDispatchedIntegrationEventHandler(features.NewMarkOrderShippedHandler(db, clock)).Handle)
	infrastructure.SubscribeIdempotent(registry, pool, inbox,
		shpcontracts.EventNameShipmentDelivered, "orders.shipment-delivered", "ShipmentDeliveredIntegrationEventHandler",
		features.NewShipmentDeliveredIntegrationEventHandler(features.NewMarkOrderDeliveredHandler(db, clock)).Handle)

	domainEventHandlers := map[string][]infrastructure.DomainEventDispatcher{
		orddomain.EventTypeOrderPlaced: {
			infrastructure.DomainEventHandler("OrderPlacedDomainEventHandler", features.NewOrderPlacedDomainEventHandler(eventBus).Handle),
		},
		orddomain.EventTypeOrderCancelled: {
			infrastructure.DomainEventHandler("OrderCancelledDomainEventHandler", features.NewOrderCancelledDomainEventHandler(eventBus).Handle),
		},
	}

	return &Module{
		Outbox:            infrastructure.NewOutboxProcessor("Orders", pool, database.OutboxQueries, signal, domainEventHandlers, tracer),
		placeOrder:        features.NewPlaceOrderHandler(db, catalog, clock),
		cancelOrder:       features.NewCancelOrderHandler(db, clock),
		getOrderByID:      features.NewGetOrderByIDHandler(pool),
		getOrders:         features.NewGetOrdersHandler(pool),
		getOrdersOverview: features.NewGetOrdersOverviewHandler(pool),
	}
}

// MapEndpoints registers the orders HTTP endpoints.
func (m *Module) MapEndpoints(mux *http.ServeMux, guard *presentation.Guard) {
	mux.HandleFunc("POST /api/orders", guard.RequirePermission(features.PermOrdersCreate, features.PlaceOrderEndpoint(m.placeOrder)))
	mux.HandleFunc("GET /api/orders", guard.RequirePermission(features.PermOrdersRead, features.GetOrdersEndpoint(m.getOrders)))
	mux.HandleFunc("GET /api/orders/overview", guard.RequirePermission(features.PermOrdersRead, features.GetOrdersOverviewEndpoint(m.getOrdersOverview)))
	mux.HandleFunc("GET /api/orders/{id}", guard.RequirePermission(features.PermOrdersRead, features.GetOrderByIDEndpoint(m.getOrderByID)))
	mux.HandleFunc("POST /api/orders/{id}/cancel", guard.RequirePermission(features.PermOrdersCreate, features.CancelOrderEndpoint(m.cancelOrder)))
}
