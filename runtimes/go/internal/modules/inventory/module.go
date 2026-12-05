// Package inventory is the Inventory module: warehouse stock, purchase orders and order reservations.
package inventory

import (
	"context"
	"net/http"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	catcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/contracts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/database"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/features"
	ordcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/contracts"
	shpcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/contracts"
)

const SchemaName = database.SchemaName

func Migrate(ctx context.Context, pool *pgxpool.Pool) error {
	return database.Migrate(ctx, pool)
}

// Module holds the inventory use case handlers and the outbox processor.
type Module struct {
	Outbox *infrastructure.OutboxProcessor

	getPurchaseOrders    *features.GetPurchaseOrdersHandler
	openPurchaseOrder    *features.OpenPurchaseOrderHandler
	receivePurchaseOrder *features.ReceivePurchaseOrderHandler
	cancelPurchaseOrder  *features.CancelPurchaseOrderHandler
	getStockItems        *features.GetStockItemsHandler
	getStockByProduct    *features.GetStockByProductHandler
	restockItem          *features.RestockItemHandler
	adjustStock          *features.AdjustStockHandler
	getStockMovements    *features.GetStockMovementsHandler
}

// New wires the inventory handlers, subscribes its integration event handlers and builds its outbox processor.
func New(
	pool *pgxpool.Pool,
	clock application.Clock,
	eventBus application.EventBus,
	registry *eventbus.TopicSubscriptionRegistry,
	tracer application.SpanRecorder,
) *Module {
	signal := infrastructure.NewOutboxSignal()
	db := database.NewDB(pool, signal)
	inbox := database.InboxQueries

	infrastructure.SubscribeIdempotent(registry, pool, inbox,
		catcontracts.EventNameProductPublished, "inventory.product-published", "ProductPublishedIntegrationEventHandler",
		features.NewProductPublishedIntegrationEventHandler(features.NewProvisionStockItemHandler(db, clock)).Handle)
	infrastructure.SubscribeIdempotent(registry, pool, inbox,
		catcontracts.EventNameProductDiscontinued, "inventory.product-discontinued", "ProductDiscontinuedIntegrationEventHandler",
		features.NewProductDiscontinuedIntegrationEventHandler(features.NewMarkStockDiscontinuedHandler(db, clock)).Handle)
	infrastructure.SubscribeIdempotent(registry, pool, inbox,
		ordcontracts.EventNameOrderPlaced, "inventory.order-placed", "OrderPlacedIntegrationEventHandler",
		features.NewOrderPlacedIntegrationEventHandler(features.NewReserveOrderStockHandler(db, clock)).Handle)
	infrastructure.SubscribeIdempotent(registry, pool, inbox,
		ordcontracts.EventNameOrderCancelled, "inventory.order-cancelled", "OrderCancelledIntegrationEventHandler",
		features.NewOrderCancelledIntegrationEventHandler(features.NewReleaseOrderStockHandler(db, clock)).Handle)
	infrastructure.SubscribeIdempotent(registry, pool, inbox,
		shpcontracts.EventNameShipmentDispatched, "inventory.shipment-dispatched", "ShipmentDispatchedIntegrationEventHandler",
		features.NewShipmentDispatchedIntegrationEventHandler(features.NewCommitDispatchedStockHandler(db, clock)).Handle)

	domainEventHandlers := map[string][]infrastructure.DomainEventDispatcher{
		invdomain.EventTypeOrderStockReserved: {
			infrastructure.DomainEventHandler("OrderStockReservedDomainEventHandler", features.NewOrderStockReservedDomainEventHandler(eventBus).Handle),
		},
		invdomain.EventTypeOrderStockRejected: {
			infrastructure.DomainEventHandler("OrderStockRejectedDomainEventHandler", features.NewOrderStockRejectedDomainEventHandler(eventBus).Handle),
		},
		invdomain.EventTypeLowStockDetected: {
			infrastructure.DomainEventHandler("LowStockDetectedDomainEventHandler", features.NewLowStockDetectedDomainEventHandler(eventBus).Handle),
		},
	}

	return &Module{
		Outbox:               infrastructure.NewOutboxProcessor("Inventory", pool, database.OutboxQueries, signal, domainEventHandlers, tracer),
		getPurchaseOrders:    features.NewGetPurchaseOrdersHandler(pool),
		openPurchaseOrder:    features.NewOpenPurchaseOrderHandler(db, clock),
		receivePurchaseOrder: features.NewReceivePurchaseOrderHandler(db, clock),
		cancelPurchaseOrder:  features.NewCancelPurchaseOrderHandler(db, clock),
		getStockItems:        features.NewGetStockItemsHandler(pool),
		getStockByProduct:    features.NewGetStockByProductHandler(pool),
		restockItem:          features.NewRestockItemHandler(db, clock),
		adjustStock:          features.NewAdjustStockHandler(db, clock),
		getStockMovements:    features.NewGetStockMovementsHandler(pool),
	}
}

// MapEndpoints registers the inventory HTTP endpoints.
func (m *Module) MapEndpoints(mux *http.ServeMux, guard *presentation.Guard) {
	mux.HandleFunc("GET /api/inventory/purchase-orders", guard.RequirePermission(features.PermInventoryModify, features.GetPurchaseOrdersEndpoint(m.getPurchaseOrders)))
	mux.HandleFunc("POST /api/inventory/purchase-orders", guard.RequirePermission(features.PermInventoryModify, features.OpenPurchaseOrderEndpoint(m.openPurchaseOrder)))
	mux.HandleFunc("POST /api/inventory/purchase-orders/{id}/receive", guard.RequirePermission(features.PermInventoryModify, features.ReceivePurchaseOrderEndpoint(m.receivePurchaseOrder)))
	mux.HandleFunc("POST /api/inventory/purchase-orders/{id}/cancel", guard.RequirePermission(features.PermInventoryModify, features.CancelPurchaseOrderEndpoint(m.cancelPurchaseOrder)))
	mux.HandleFunc("GET /api/inventory/stock", features.GetStockItemsEndpoint(m.getStockItems))
	mux.HandleFunc("GET /api/inventory/stock/{productId}", features.GetStockByProductEndpoint(m.getStockByProduct))
	mux.HandleFunc("POST /api/inventory/stock/{productId}/restock", guard.RequirePermission(features.PermInventoryModify, features.RestockItemEndpoint(m.restockItem)))
	mux.HandleFunc("PUT /api/inventory/stock/{productId}/adjust", guard.RequirePermission(features.PermInventoryModify, features.AdjustStockEndpoint(m.adjustStock)))
	mux.HandleFunc("GET /api/inventory/movements", guard.RequirePermission(features.PermInventoryRead, features.GetStockMovementsEndpoint(m.getStockMovements)))
}
