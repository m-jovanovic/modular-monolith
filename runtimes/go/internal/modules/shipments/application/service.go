package application

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	invie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/integrationevents"
	ordie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/integrationevents"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application/abstractions"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application/shipments/cancelshipmentbyorder"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application/shipments/confirmshipmentdelivery"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application/shipments/createshipmentfororder"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application/shipments/dispatchshipment"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application/shipments/getshipmentbyid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application/shipments/getshipments"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application/shipments/markshipmentpacked"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application/shipments/startshipmentpicking"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
)

type (
	Store                          = abstractions.Store
	ShipmentItemResponse           = getshipmentbyid.ShipmentItemResponse
	ShipmentResponse               = getshipmentbyid.ShipmentResponse
	CreateShipmentForOrderCommand  = createshipmentfororder.Command
	StartShipmentPickingCommand    = startshipmentpicking.Command
	MarkShipmentPackedCommand      = markshipmentpacked.Command
	DispatchShipmentCommand        = dispatchshipment.Command
	ConfirmShipmentDeliveryCommand = confirmshipmentdelivery.Command
	CancelShipmentByOrderCommand   = cancelshipmentbyorder.Command
	GetShipmentsQuery              = getshipments.Query
	GetShipmentByIDQuery           = getshipmentbyid.Query
)

type Service struct {
	startPicking              *startshipmentpicking.Handler
	markPacked                *markshipmentpacked.Handler
	dispatch                  *dispatchshipment.Handler
	shipmentDispatchedHandler *dispatchshipment.DomainEventHandler
	confirmDelivery           *confirmshipmentdelivery.Handler
	shipmentDeliveredHandler  *confirmshipmentdelivery.DomainEventHandler
	getShipments              *getshipments.Handler
	getShipmentByID           *getshipmentbyid.Handler
	orderStockReservedHandler *createshipmentfororder.OrderStockReservedIntegrationEventHandler
	orderCancelledHandler     *cancelshipmentbyorder.OrderCancelledIntegrationEventHandler
}

func NewService(store Store, clock application.Clock, eventBus application.EventBus) *Service {
	createForOrder := createshipmentfororder.NewHandler(store, clock)
	cancelByOrder := cancelshipmentbyorder.NewHandler(store, clock)

	return &Service{
		startPicking:              startshipmentpicking.NewHandler(store, clock),
		markPacked:                markshipmentpacked.NewHandler(store, clock),
		dispatch:                  dispatchshipment.NewHandler(store, clock),
		shipmentDispatchedHandler: dispatchshipment.NewDomainEventHandler(eventBus),
		confirmDelivery:           confirmshipmentdelivery.NewHandler(store, clock),
		shipmentDeliveredHandler:  confirmshipmentdelivery.NewDomainEventHandler(eventBus),
		getShipments:              getshipments.NewHandler(store),
		getShipmentByID:           getshipmentbyid.NewHandler(store),
		orderStockReservedHandler: createshipmentfororder.NewOrderStockReservedIntegrationEventHandler(createForOrder),
		orderCancelledHandler:     cancelshipmentbyorder.NewOrderCancelledIntegrationEventHandler(cancelByOrder),
	}
}

func (s *Service) StartPicking(ctx context.Context, shipmentID uuid.UUID) (domain.Result[struct{}], error) {
	return s.startPicking.Handle(ctx, startshipmentpicking.Command{ShipmentID: shipmentID})
}

func (s *Service) MarkPacked(ctx context.Context, shipmentID uuid.UUID) (domain.Result[struct{}], error) {
	return s.markPacked.Handle(ctx, markshipmentpacked.Command{ShipmentID: shipmentID})
}

func (s *Service) Dispatch(ctx context.Context, shipmentID uuid.UUID, carrier string, trackingCode *string) (domain.Result[struct{}], error) {
	return s.dispatch.Handle(ctx, dispatchshipment.Command{
		ShipmentID:   shipmentID,
		Carrier:      carrier,
		TrackingCode: trackingCode,
	})
}

func (s *Service) ConfirmDelivery(ctx context.Context, shipmentID uuid.UUID) (domain.Result[struct{}], error) {
	return s.confirmDelivery.Handle(ctx, confirmshipmentdelivery.Command{ShipmentID: shipmentID})
}

func (s *Service) GetShipments(ctx context.Context, status string, customerID *uuid.UUID) (domain.Result[[]ShipmentResponse], error) {
	return s.getShipments.Handle(ctx, getshipments.Query{Status: status, CustomerID: customerID})
}

func (s *Service) GetShipmentByID(ctx context.Context, shipmentID uuid.UUID, customerID *uuid.UUID) (domain.Result[ShipmentResponse], error) {
	return s.getShipmentByID.Handle(ctx, getshipmentbyid.Query{ShipmentID: shipmentID, CustomerID: customerID})
}

func (s *Service) HandleShipmentDispatchedDomainEvent(ctx context.Context, evt shpdomain.ShipmentDispatchedDomainEvent) error {
	return s.shipmentDispatchedHandler.Handle(ctx, evt)
}

func (s *Service) HandleShipmentDeliveredDomainEvent(ctx context.Context, evt shpdomain.ShipmentDeliveredDomainEvent) error {
	return s.shipmentDeliveredHandler.Handle(ctx, evt)
}

func (s *Service) OnOrderStockReserved(ctx context.Context, evt invie.OrderStockReservedIntegrationEvent) error {
	return s.orderStockReservedHandler.Handle(ctx, evt)
}

func (s *Service) OnOrderCancelled(ctx context.Context, evt ordie.OrderCancelledIntegrationEvent) error {
	return s.orderCancelledHandler.Handle(ctx, evt)
}
