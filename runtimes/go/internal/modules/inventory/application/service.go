package application

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	catie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/integrationevents"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/abstractions"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/movements/getstockmovements"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/reservations/commitdispatchedstock"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/reservations/releaseorderstock"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/reservations/reserveorderstock"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/stock/adjuststock"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/stock/getstockbyproduct"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/stock/getstockitems"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/stock/markstockdiscontinued"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/stock/provisionstockitem"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/stock/restockitem"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
	ordie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/integrationevents"
	shpie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/integrationevents"
)

type (
	PurchaseOrderStore           = abstractions.PurchaseOrderStore
	Store                        = abstractions.Store
	StockItemResponse            = getstockbyproduct.StockItemResponse
	StockMovementResponse        = getstockmovements.StockMovementResponse
	ReserveOrderStockLine        = reserveorderstock.ReserveOrderStockLine
	ProvisionStockItemCommand    = provisionstockitem.Command
	RestockItemCommand           = restockitem.Command
	AdjustStockCommand           = adjuststock.Command
	MarkStockDiscontinuedCommand = markstockdiscontinued.Command
	GetStockItemsQuery           = getstockitems.Query
	GetStockByProductQuery       = getstockbyproduct.Query
	GetStockMovementsQuery       = getstockmovements.Query
	ReserveOrderStockCommand     = reserveorderstock.Command
	ReleaseOrderStockCommand     = releaseorderstock.Command
	CommitDispatchedStockCommand = commitdispatchedstock.Command
)

type Service struct {
	store Store
	clock application.Clock

	provisionStockItem          *provisionstockitem.Handler
	productPublishedHandler     *provisionstockitem.ProductPublishedIntegrationEventHandler
	restockItem                 *restockitem.Handler
	adjustStock                 *adjuststock.Handler
	lowStockDetectedHandler     *adjuststock.LowStockDetectedDomainEventHandler
	markStockDiscontinued       *markstockdiscontinued.Handler
	productDiscontinuedHandler  *markstockdiscontinued.ProductDiscontinuedIntegrationEventHandler
	getStockItems               *getstockitems.Handler
	getStockByProduct           *getstockbyproduct.Handler
	getStockMovements           *getstockmovements.Handler
	reserveOrderStock           *reserveorderstock.Handler
	orderPlacedHandler          *reserveorderstock.OrderPlacedIntegrationEventHandler
	orderStockReservedHandler   *reserveorderstock.OrderStockReservedDomainEventHandler
	orderStockRejectedHandler   *reserveorderstock.OrderStockRejectedDomainEventHandler
	releaseOrderStock           *releaseorderstock.Handler
	orderCancelledHandler       *releaseorderstock.OrderCancelledIntegrationEventHandler
	commitDispatchedStock       *commitdispatchedstock.Handler
	shipmentDispatchedHandler   *commitdispatchedstock.ShipmentDispatchedIntegrationEventHandler
}

func NewService(store Store, clock application.Clock, eventBus application.EventBus) *Service {
	provision := provisionstockitem.NewHandler(store, clock)
	markDisc := markstockdiscontinued.NewHandler(store, clock)
	reserve := reserveorderstock.NewHandler(store, clock)
	release := releaseorderstock.NewHandler(store, clock)
	commit := commitdispatchedstock.NewHandler(store, clock)
	return &Service{
		store: store,
		clock: clock,

		provisionStockItem:          provision,
		productPublishedHandler:     provisionstockitem.NewProductPublishedIntegrationEventHandler(provision),
		restockItem:                 restockitem.NewHandler(store, clock),
		adjustStock:                 adjuststock.NewHandler(store, clock),
		lowStockDetectedHandler:     adjuststock.NewLowStockDetectedDomainEventHandler(eventBus),
		markStockDiscontinued:       markDisc,
		productDiscontinuedHandler:  markstockdiscontinued.NewProductDiscontinuedIntegrationEventHandler(markDisc),
		getStockItems:               getstockitems.NewHandler(store),
		getStockByProduct:           getstockbyproduct.NewHandler(store),
		getStockMovements:           getstockmovements.NewHandler(store),
		reserveOrderStock:           reserve,
		orderPlacedHandler:          reserveorderstock.NewOrderPlacedIntegrationEventHandler(reserve),
		orderStockReservedHandler:   reserveorderstock.NewOrderStockReservedDomainEventHandler(eventBus),
		orderStockRejectedHandler:   reserveorderstock.NewOrderStockRejectedDomainEventHandler(eventBus),
		releaseOrderStock:           release,
		orderCancelledHandler:       releaseorderstock.NewOrderCancelledIntegrationEventHandler(release),
		commitDispatchedStock:       commit,
		shipmentDispatchedHandler:   commitdispatchedstock.NewShipmentDispatchedIntegrationEventHandler(commit),
	}
}

func (s *Service) ProvisionStockItem(ctx context.Context, productID uuid.UUID, sku, productName string, initialQty, reorderThreshold int) error {
	return s.provisionStockItem.Handle(ctx, provisionstockitem.Command{
		ProductID:        productID,
		SKU:              sku,
		ProductName:      productName,
		InitialQuantity:  initialQty,
		ReorderThreshold: reorderThreshold,
	})
}

func (s *Service) RestockItem(ctx context.Context, productID uuid.UUID, quantity int, reference string) (domain.Result[struct{}], error) {
	return s.restockItem.Handle(ctx, restockitem.Command{
		ProductID: productID,
		Quantity:  quantity,
		Reference: reference,
	})
}

func (s *Service) AdjustStock(ctx context.Context, productID uuid.UUID, quantityDelta int, reorderThreshold *int, reason string) (domain.Result[struct{}], error) {
	return s.adjustStock.Handle(ctx, adjuststock.Command{
		ProductID:        productID,
		QuantityDelta:    quantityDelta,
		ReorderThreshold: reorderThreshold,
		Reason:           reason,
	})
}

func (s *Service) ReserveOrderStock(
	ctx context.Context,
	orderID uuid.UUID,
	orderNumber, recipientName, street, city, country, postal string,
	lines []ReserveOrderStockLine,
) error {
	return s.reserveOrderStock.Handle(ctx, reserveorderstock.Command{
		OrderID:            orderID,
		OrderNumber:        orderNumber,
		RecipientName:      recipientName,
		ShippingStreet:     street,
		ShippingCity:       city,
		ShippingCountry:    country,
		ShippingPostalCode: postal,
		Lines:              lines,
	})
}

func (s *Service) ReleaseOrderStock(ctx context.Context, orderID uuid.UUID, orderNumber string) error {
	return s.releaseOrderStock.Handle(ctx, releaseorderstock.Command{
		OrderID:     orderID,
		OrderNumber: orderNumber,
	})
}

func (s *Service) CommitDispatchedStock(ctx context.Context, orderID uuid.UUID, shipmentNumber string) error {
	return s.commitDispatchedStock.Handle(ctx, commitdispatchedstock.Command{
		OrderID:        orderID,
		ShipmentNumber: shipmentNumber,
	})
}

func (s *Service) MarkStockDiscontinued(ctx context.Context, productID uuid.UUID) error {
	return s.markStockDiscontinued.Handle(ctx, markstockdiscontinued.Command{ProductID: productID})
}

func (s *Service) GetStockItems(ctx context.Context, lowStockOnly bool) (domain.Result[[]StockItemResponse], error) {
	return s.getStockItems.Handle(ctx, getstockitems.Query{LowStockOnly: lowStockOnly})
}

func (s *Service) GetStockByProduct(ctx context.Context, productID uuid.UUID) (domain.Result[StockItemResponse], error) {
	return s.getStockByProduct.Handle(ctx, getstockbyproduct.Query{ProductID: productID})
}

func (s *Service) GetStockMovements(ctx context.Context, productID *uuid.UUID, limit int) (domain.Result[[]StockMovementResponse], error) {
	return s.getStockMovements.Handle(ctx, getstockmovements.Query{ProductID: productID, Limit: limit})
}

func (s *Service) HandleOrderStockReservedDomainEvent(ctx context.Context, evt invdomain.OrderStockReservedDomainEvent) error {
	return s.orderStockReservedHandler.Handle(ctx, evt)
}

func (s *Service) HandleOrderStockRejectedDomainEvent(ctx context.Context, evt invdomain.OrderStockRejectedDomainEvent) error {
	return s.orderStockRejectedHandler.Handle(ctx, evt)
}

func (s *Service) HandleLowStockDetectedDomainEvent(ctx context.Context, evt invdomain.LowStockDetectedDomainEvent) error {
	return s.lowStockDetectedHandler.Handle(ctx, evt)
}

func (s *Service) OnProductPublished(ctx context.Context, evt catie.ProductPublishedIntegrationEvent) error {
	return s.productPublishedHandler.Handle(ctx, evt)
}

func (s *Service) OnProductDiscontinued(ctx context.Context, evt catie.ProductDiscontinuedIntegrationEvent) error {
	return s.productDiscontinuedHandler.Handle(ctx, evt)
}

func (s *Service) OnOrderPlaced(ctx context.Context, evt ordie.OrderPlacedIntegrationEvent) error {
	return s.orderPlacedHandler.Handle(ctx, evt)
}

func (s *Service) OnOrderCancelled(ctx context.Context, evt ordie.OrderCancelledIntegrationEvent) error {
	return s.orderCancelledHandler.Handle(ctx, evt)
}

func (s *Service) OnShipmentDispatched(ctx context.Context, evt shpie.ShipmentDispatchedIntegrationEvent) error {
	return s.shipmentDispatchedHandler.Handle(ctx, evt)
}
