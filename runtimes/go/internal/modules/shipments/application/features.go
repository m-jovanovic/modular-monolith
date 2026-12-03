package application

import (
	"context"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	invie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/integrationevents"
	ordie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/integrationevents"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
	shpie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/integrationevents"
)

type ShipmentItemResponse struct {
	ID          string `json:"id"`
	ProductID   string `json:"productId"`
	SKU         string `json:"sku"`
	ProductName string `json:"productName"`
	Quantity    int    `json:"quantity"`
}

type ShipmentResponse struct {
	ID                 string                 `json:"id"`
	ShipmentNumber     string                 `json:"shipmentNumber"`
	OrderID            string                 `json:"orderId"`
	OrderNumber        string                 `json:"orderNumber"`
	RecipientName      string                 `json:"recipientName"`
	ShippingStreet     string                 `json:"shippingStreet"`
	ShippingCity       string                 `json:"shippingCity"`
	ShippingCountry    string                 `json:"shippingCountry"`
	ShippingPostalCode string                 `json:"shippingPostalCode"`
	Status             string                 `json:"status"`
	Carrier            *string                `json:"carrier"`
	TrackingCode       *string                `json:"trackingCode"`
	CreatedAtUTC       string                 `json:"createdAtUtc"`
	DispatchedAtUTC    *string                `json:"dispatchedAtUtc"`
	DeliveredAtUTC     *string                `json:"deliveredAtUtc"`
	Items              []ShipmentItemResponse `json:"items"`
}

type Store interface {
	GetByID(ctx context.Context, id uuid.UUID) (*shpdomain.Shipment, error)
	GetByOrderID(ctx context.Context, orderID uuid.UUID) (*shpdomain.Shipment, error)
	InsertShipment(ctx context.Context, s *shpdomain.Shipment) error
	SaveShipment(ctx context.Context, s *shpdomain.Shipment) error

	QueryShipments(ctx context.Context, status string) ([]ShipmentResponse, error)
	QueryShipmentByID(ctx context.Context, id uuid.UUID) (*ShipmentResponse, error)
}

type Service struct {
	store    Store
	clock    application.Clock
	eventBus application.EventBus
}

func NewService(store Store, clock application.Clock, eventBus application.EventBus) *Service {
	return &Service{
		store:    store,
		clock:    clock,
		eventBus: eventBus,
	}
}

func (s *Service) StartPicking(ctx context.Context, shipmentID uuid.UUID) (domain.Result[struct{}], error) {
	if shipmentID == uuid.Nil {
		return domain.FailureUnit(domain.NewValidation(
			domain.NewValidationFieldError("ShipmentId.Invalid", "ShipmentId is required."),
		)), nil
	}
	sh, err := s.store.GetByID(ctx, shipmentID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if sh == nil {
		return domain.FailureUnit(shpdomain.ErrShipmentNotFound(shipmentID)), nil
	}
	res := sh.StartPicking(s.clock.NowUTC())
	if res.IsFailure() {
		return res, nil
	}
	if err := s.store.SaveShipment(ctx, sh); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}

func (s *Service) MarkPacked(ctx context.Context, shipmentID uuid.UUID) (domain.Result[struct{}], error) {
	if shipmentID == uuid.Nil {
		return domain.FailureUnit(domain.NewValidation(
			domain.NewValidationFieldError("ShipmentId.Invalid", "ShipmentId is required."),
		)), nil
	}
	sh, err := s.store.GetByID(ctx, shipmentID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if sh == nil {
		return domain.FailureUnit(shpdomain.ErrShipmentNotFound(shipmentID)), nil
	}
	res := sh.MarkPacked(s.clock.NowUTC())
	if res.IsFailure() {
		return res, nil
	}
	if err := s.store.SaveShipment(ctx, sh); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}

func (s *Service) Dispatch(ctx context.Context, shipmentID uuid.UUID, carrier string, trackingCode *string) (domain.Result[struct{}], error) {
	var verrs []domain.Error
	if shipmentID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("ShipmentId.Invalid", "ShipmentId is required."))
	}
	if strings.TrimSpace(carrier) == "" || len(strings.TrimSpace(carrier)) > 80 {
		verrs = append(verrs, domain.NewValidationFieldError("Carrier.Invalid", "Carrier is required and must not exceed 80 characters."))
	}
	if trackingCode != nil && len(*trackingCode) > 80 {
		verrs = append(verrs, domain.NewValidationFieldError("TrackingCode.Invalid", "TrackingCode must not exceed 80 characters."))
	}
	if len(verrs) > 0 {
		return domain.FailureUnit(domain.NewValidation(verrs...)), nil
	}

	sh, err := s.store.GetByID(ctx, shipmentID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if sh == nil {
		return domain.FailureUnit(shpdomain.ErrShipmentNotFound(shipmentID)), nil
	}

	res := sh.Dispatch(carrier, trackingCode, s.clock.NowUTC())
	if res.IsFailure() {
		return res, nil
	}
	if err := s.store.SaveShipment(ctx, sh); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}

func (s *Service) ConfirmDelivery(ctx context.Context, shipmentID uuid.UUID) (domain.Result[struct{}], error) {
	if shipmentID == uuid.Nil {
		return domain.FailureUnit(domain.NewValidation(
			domain.NewValidationFieldError("ShipmentId.Invalid", "ShipmentId is required."),
		)), nil
	}
	sh, err := s.store.GetByID(ctx, shipmentID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if sh == nil {
		return domain.FailureUnit(shpdomain.ErrShipmentNotFound(shipmentID)), nil
	}
	res := sh.ConfirmDelivery(s.clock.NowUTC())
	if res.IsFailure() {
		return res, nil
	}
	if err := s.store.SaveShipment(ctx, sh); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}

func (s *Service) GetShipments(ctx context.Context, status string) (domain.Result[[]ShipmentResponse], error) {
	list, err := s.store.QueryShipments(ctx, status)
	if err != nil {
		return domain.Result[[]ShipmentResponse]{}, err
	}
	if list == nil {
		list = make([]ShipmentResponse, 0)
	}
	return domain.Success(list), nil
}

func (s *Service) GetShipmentByID(ctx context.Context, shipmentID uuid.UUID) (domain.Result[ShipmentResponse], error) {
	sh, err := s.store.QueryShipmentByID(ctx, shipmentID)
	if err != nil {
		return domain.Result[ShipmentResponse]{}, err
	}
	if sh == nil {
		return domain.Failure[ShipmentResponse](shpdomain.ErrShipmentNotFound(shipmentID)), nil
	}
	return domain.Success(*sh), nil
}

// Outbox DomainEvent -> IntegrationEvent handlers

func (s *Service) HandleShipmentDispatchedDomainEvent(ctx context.Context, evt shpdomain.ShipmentDispatchedDomainEvent) error {
	return s.eventBus.Publish(ctx, shpie.ShipmentDispatchedIntegrationEvent{
		ID:             evt.ID,
		OccurredAtUTC:  evt.OccurredAtUTC,
		ShipmentID:     evt.ShipmentID,
		ShipmentNumber: evt.ShipmentNumber,
		OrderID:        evt.OrderID,
		Carrier:        evt.Carrier,
		TrackingCode:   evt.TrackingCode,
	})
}

func (s *Service) HandleShipmentDeliveredDomainEvent(ctx context.Context, evt shpdomain.ShipmentDeliveredDomainEvent) error {
	return s.eventBus.Publish(ctx, shpie.ShipmentDeliveredIntegrationEvent{
		ID:             evt.ID,
		OccurredAtUTC:  evt.OccurredAtUTC,
		ShipmentID:     evt.ShipmentID,
		ShipmentNumber: evt.ShipmentNumber,
		OrderID:        evt.OrderID,
		DeliveredAtUTC: evt.DeliveredAtUTC,
	})
}

// Inbound IntegrationEvent handlers

func (s *Service) OnOrderStockReserved(ctx context.Context, evt invie.OrderStockReservedIntegrationEvent) error {
	existing, err := s.store.GetByOrderID(ctx, evt.OrderID)
	if err != nil || existing != nil {
		return err
	}

	items := make([]shpdomain.ShipmentItemInput, 0, len(evt.ReservedItems))
	for _, i := range evt.ReservedItems {
		items = append(items, shpdomain.ShipmentItemInput{
			ProductID:   i.ProductID,
			SKU:         i.SKU,
			ProductName: i.ProductName,
			Quantity:    i.Quantity,
		})
	}

	sh := shpdomain.CreateShipment(
		evt.OrderID,
		evt.OrderNumber,
		evt.RecipientName,
		evt.ShippingStreet,
		evt.ShippingCity,
		evt.ShippingCountry,
		evt.ShippingPostalCode,
		items,
		s.clock.NowUTC(),
	)
	return s.store.InsertShipment(ctx, sh)
}

func (s *Service) OnOrderCancelled(ctx context.Context, evt ordie.OrderCancelledIntegrationEvent) error {
	sh, err := s.store.GetByOrderID(ctx, evt.OrderID)
	if err != nil || sh == nil {
		return err
	}
	res := sh.CancelBeforeDispatch(s.clock.NowUTC())
	if res.IsFailure() {
		// Already Dispatched/Delivered -> preserve warehouse integrity as no-op.
		return nil
	}
	return s.store.SaveShipment(ctx, sh)
}
