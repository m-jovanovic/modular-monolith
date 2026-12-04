package application

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/publicapi"
	invie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/integrationevents"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application/abstractions"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application/customers/updatecustomerprofile"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application/customers/upsertcustomer"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application/orders/cancelorder"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application/orders/confirmorderstock"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application/orders/getorderbyid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application/orders/getorders"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application/orders/getordersoverview"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application/orders/markorderdelivered"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application/orders/markordershipped"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application/orders/placeorder"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application/orders/rejectorderstock"
	orddomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/domain"
	shpie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/integrationevents"
	usersie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/integrationevents"
)

type (
	Store                        = abstractions.Store
	OrderItemResponse            = getorderbyid.OrderItemResponse
	OrderResponse                = getorderbyid.OrderResponse
	OrdersOverviewResponse       = getordersoverview.OrdersOverviewResponse
	PlaceOrderLineRequest        = placeorder.PlaceOrderLineRequest
	PlaceOrderCommand            = placeorder.Command
	CancelOrderCommand           = cancelorder.Command
	ConfirmOrderStockCommand     = confirmorderstock.Command
	RejectOrderStockCommand      = rejectorderstock.Command
	MarkOrderShippedCommand      = markordershipped.Command
	MarkOrderDeliveredCommand    = markorderdelivered.Command
	GetOrderByIDQuery            = getorderbyid.Query
	GetOrdersQuery               = getorders.Query
	GetOrdersOverviewQuery       = getordersoverview.Query
	UpsertCustomerCommand        = upsertcustomer.Command
	UpdateCustomerProfileCommand = updatecustomerprofile.Command
)

type Service struct {
	placeOrder                *placeorder.Handler
	orderPlacedHandler        *placeorder.DomainEventHandler
	cancelOrder               *cancelorder.Handler
	orderCancelledHandler     *cancelorder.DomainEventHandler
	confirmOrderStockHandler  *confirmorderstock.OrderStockReservedIntegrationEventHandler
	rejectOrderStockHandler   *rejectorderstock.OrderStockRejectedIntegrationEventHandler
	markOrderShippedHandler   *markordershipped.ShipmentDispatchedIntegrationEventHandler
	markOrderDeliveredHandler *markorderdelivered.ShipmentDeliveredIntegrationEventHandler
	getOrderByID              *getorderbyid.Handler
	getOrders                 *getorders.Handler
	getOrdersOverview         *getordersoverview.Handler
	userRegisteredHandler     *upsertcustomer.UserRegisteredIntegrationEventHandler
	userProfileUpdatedHandler *updatecustomerprofile.UserProfileUpdatedIntegrationEventHandler
}

func NewService(store Store, catalog publicapi.CatalogPublicAPI, clock application.Clock, eventBus application.EventBus) *Service {
	upsertCust := upsertcustomer.NewHandler(store, clock)
	updateCust := updatecustomerprofile.NewHandler(store)
	confirmStock := confirmorderstock.NewHandler(store, clock)
	rejectStock := rejectorderstock.NewHandler(store, clock)
	markShipped := markordershipped.NewHandler(store, clock)
	markDelivered := markorderdelivered.NewHandler(store, clock)

	return &Service{
		placeOrder:                placeorder.NewHandler(store, catalog, clock),
		orderPlacedHandler:        placeorder.NewDomainEventHandler(eventBus),
		cancelOrder:               cancelorder.NewHandler(store, clock),
		orderCancelledHandler:     cancelorder.NewDomainEventHandler(eventBus),
		confirmOrderStockHandler:  confirmorderstock.NewOrderStockReservedIntegrationEventHandler(confirmStock),
		rejectOrderStockHandler:   rejectorderstock.NewOrderStockRejectedIntegrationEventHandler(rejectStock),
		markOrderShippedHandler:   markordershipped.NewShipmentDispatchedIntegrationEventHandler(markShipped),
		markOrderDeliveredHandler: markorderdelivered.NewShipmentDeliveredIntegrationEventHandler(markDelivered),
		getOrderByID:              getorderbyid.NewHandler(store),
		getOrders:                 getorders.NewHandler(store),
		getOrdersOverview:         getordersoverview.NewHandler(store),
		userRegisteredHandler:     upsertcustomer.NewUserRegisteredIntegrationEventHandler(upsertCust),
		userProfileUpdatedHandler: updatecustomerprofile.NewUserProfileUpdatedIntegrationEventHandler(updateCust),
	}
}

func (s *Service) PlaceOrder(ctx context.Context, cmd PlaceOrderCommand) (domain.Result[uuid.UUID], error) {
	return s.placeOrder.Handle(ctx, cmd)
}

func (s *Service) CancelOrder(ctx context.Context, orderID uuid.UUID, reason string, customerID *uuid.UUID) (domain.Result[struct{}], error) {
	return s.cancelOrder.Handle(ctx, cancelorder.Command{OrderID: orderID, Reason: reason, CustomerID: customerID})
}

func (s *Service) GetOrderByID(ctx context.Context, orderID uuid.UUID, customerID *uuid.UUID) (domain.Result[OrderResponse], error) {
	return s.getOrderByID.Handle(ctx, getorderbyid.Query{OrderID: orderID, CustomerID: customerID})
}

func (s *Service) GetOrders(ctx context.Context, customerID *uuid.UUID, status string, page, pageSize int) (domain.Result[application.PagedList[OrderResponse]], error) {
	return s.getOrders.Handle(ctx, getorders.Query{
		CustomerID: customerID,
		Status:     status,
		Page:       page,
		PageSize:   pageSize,
	})
}

func (s *Service) GetOrdersOverview(ctx context.Context, customerID *uuid.UUID) (domain.Result[OrdersOverviewResponse], error) {
	return s.getOrdersOverview.Handle(ctx, getordersoverview.Query{CustomerID: customerID})
}

func (s *Service) HandleOrderPlacedDomainEvent(ctx context.Context, evt orddomain.OrderPlacedDomainEvent) error {
	return s.orderPlacedHandler.Handle(ctx, evt)
}

func (s *Service) HandleOrderCancelledDomainEvent(ctx context.Context, evt orddomain.OrderCancelledDomainEvent) error {
	return s.orderCancelledHandler.Handle(ctx, evt)
}

func (s *Service) OnUserRegistered(ctx context.Context, evt usersie.UserRegisteredIntegrationEvent) error {
	return s.userRegisteredHandler.Handle(ctx, evt)
}

func (s *Service) OnUserProfileUpdated(ctx context.Context, evt usersie.UserProfileUpdatedIntegrationEvent) error {
	return s.userProfileUpdatedHandler.Handle(ctx, evt)
}

func (s *Service) OnOrderStockReserved(ctx context.Context, evt invie.OrderStockReservedIntegrationEvent) error {
	return s.confirmOrderStockHandler.Handle(ctx, evt)
}

func (s *Service) OnOrderStockRejected(ctx context.Context, evt invie.OrderStockRejectedIntegrationEvent) error {
	return s.rejectOrderStockHandler.Handle(ctx, evt)
}

func (s *Service) OnShipmentDispatched(ctx context.Context, evt shpie.ShipmentDispatchedIntegrationEvent) error {
	return s.markOrderShippedHandler.Handle(ctx, evt)
}

func (s *Service) OnShipmentDelivered(ctx context.Context, evt shpie.ShipmentDeliveredIntegrationEvent) error {
	return s.markOrderDeliveredHandler.Handle(ctx, evt)
}
