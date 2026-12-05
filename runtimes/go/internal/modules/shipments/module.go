// Package shipments is the Shipments module: warehouse fulfillment from picking to delivery.
package shipments

import (
	"context"
	"net/http"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	invcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/contracts"
	ordcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/contracts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/database"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/features"
)

const SchemaName = database.SchemaName

func Migrate(ctx context.Context, pool *pgxpool.Pool) error {
	return database.Migrate(ctx, pool)
}

// Module holds the shipments use case handlers and the outbox processor.
type Module struct {
	Outbox *infrastructure.OutboxProcessor

	startPicking    *features.StartShipmentPickingHandler
	markPacked      *features.MarkShipmentPackedHandler
	dispatch        *features.DispatchShipmentHandler
	confirmDelivery *features.ConfirmShipmentDeliveryHandler
	getShipments    *features.GetShipmentsHandler
	getShipmentByID *features.GetShipmentByIDHandler
}

// New wires the shipments handlers, subscribes its integration event handlers and builds its outbox processor.
func New(
	pool *pgxpool.Pool,
	clock application.Clock,
	eventBus application.EventBus,
	registry *eventbus.TopicSubscriptionRegistry,
	tracer application.SpanRecorder,
) *Module {
	signal := infrastructure.NewOutboxSignal()
	db := database.NewDB(pool, signal)

	orderStockReserved := features.NewOrderStockReservedIntegrationEventHandler(features.NewCreateShipmentForOrderHandler(db, clock))
	infrastructure.SubscribeIdempotent(registry, pool, database.InboxQueries,
		invcontracts.EventNameOrderStockReserved, "shipments.order-stock-reserved", "OrderStockReservedIntegrationEventHandler",
		orderStockReserved.Handle)

	orderCancelled := features.NewOrderCancelledIntegrationEventHandler(features.NewCancelShipmentByOrderHandler(db, clock))
	infrastructure.SubscribeIdempotent(registry, pool, database.InboxQueries,
		ordcontracts.EventNameOrderCancelled, "shipments.order-cancelled", "OrderCancelledIntegrationEventHandler",
		orderCancelled.Handle)

	domainEventHandlers := map[string][]infrastructure.DomainEventDispatcher{
		shpdomain.EventTypeShipmentDispatched: {
			infrastructure.DomainEventHandler("ShipmentDispatchedDomainEventHandler", features.NewShipmentDispatchedDomainEventHandler(eventBus).Handle),
		},
		shpdomain.EventTypeShipmentDelivered: {
			infrastructure.DomainEventHandler("ShipmentDeliveredDomainEventHandler", features.NewShipmentDeliveredDomainEventHandler(eventBus).Handle),
		},
	}

	return &Module{
		Outbox:          infrastructure.NewOutboxProcessor("Shipments", pool, database.OutboxQueries, signal, domainEventHandlers, tracer),
		startPicking:    features.NewStartShipmentPickingHandler(db, clock),
		markPacked:      features.NewMarkShipmentPackedHandler(db, clock),
		dispatch:        features.NewDispatchShipmentHandler(db, clock),
		confirmDelivery: features.NewConfirmShipmentDeliveryHandler(db, clock),
		getShipments:    features.NewGetShipmentsHandler(pool),
		getShipmentByID: features.NewGetShipmentByIDHandler(pool),
	}
}

// MapEndpoints registers the shipments HTTP endpoints.
func (m *Module) MapEndpoints(mux *http.ServeMux, guard *presentation.Guard) {
	mux.HandleFunc("GET /api/shipments", guard.RequirePermission(features.PermShipmentsRead, features.GetShipmentsEndpoint(m.getShipments)))
	mux.HandleFunc("GET /api/shipments/{id}", guard.RequirePermission(features.PermShipmentsRead, features.GetShipmentByIDEndpoint(m.getShipmentByID)))
	mux.HandleFunc("POST /api/shipments/{id}/start-picking", guard.RequirePermission(features.PermShipmentsManage, features.StartShipmentPickingEndpoint(m.startPicking)))
	mux.HandleFunc("POST /api/shipments/{id}/pack", guard.RequirePermission(features.PermShipmentsManage, features.MarkShipmentPackedEndpoint(m.markPacked)))
	mux.HandleFunc("POST /api/shipments/{id}/dispatch", guard.RequirePermission(features.PermShipmentsManage, features.DispatchShipmentEndpoint(m.dispatch)))
	mux.HandleFunc("POST /api/shipments/{id}/deliver", guard.RequirePermission(features.PermShipmentsManage, features.ConfirmShipmentDeliveryEndpoint(m.confirmDelivery)))
}
