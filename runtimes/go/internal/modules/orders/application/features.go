package application

import (
	"context"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/publicapi"
	invie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/integrationevents"
	orddomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/domain"
	ordie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/integrationevents"
	shpie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/integrationevents"
	usersie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/integrationevents"
)

type OrderItemResponse struct {
	ID          string  `json:"id"`
	ProductID   string  `json:"productId"`
	SKU         string  `json:"sku"`
	ProductName string  `json:"productName"`
	Quantity    int     `json:"quantity"`
	UnitPrice   float64 `json:"unitPrice"`
	LineTotal   float64 `json:"lineTotal"`
}

type OrderResponse struct {
	ID                 string              `json:"id"`
	OrderNumber        string              `json:"orderNumber"`
	CustomerID         string              `json:"customerId"`
	CustomerName       string              `json:"customerName"`
	CustomerEmail      string              `json:"customerEmail"`
	ShippingStreet     string              `json:"shippingStreet"`
	ShippingCity       string              `json:"shippingCity"`
	ShippingCountry    string              `json:"shippingCountry"`
	ShippingPostalCode string              `json:"shippingPostalCode"`
	Currency           string              `json:"currency"`
	TotalAmount        float64             `json:"totalAmount"`
	Status             string              `json:"status"`
	Carrier            *string             `json:"carrier"`
	TrackingCode       *string             `json:"trackingCode"`
	RejectionReason    *string             `json:"rejectionReason"`
	CancellationReason *string             `json:"cancellationReason"`
	CreatedAtUTC       string              `json:"createdAtUtc"`
	UpdatedAtUTC       string              `json:"updatedAtUtc"`
	Items              []OrderItemResponse `json:"items"`
}

type OrdersOverviewResponse struct {
	TotalOrders              int     `json:"totalOrders"`
	PendingStockCount        int     `json:"pendingStockCount"`
	ConfirmedCount           int     `json:"confirmedCount"`
	ShippedCount             int     `json:"shippedCount"`
	DeliveredCount           int     `json:"deliveredCount"`
	RejectedOrCancelledCount int     `json:"rejectedOrCancelledCount"`
	ConfirmedRevenue         float64 `json:"confirmedRevenue"`
}

type PlaceOrderLineRequest struct {
	ProductID uuid.UUID
	Quantity  int
}

type PlaceOrderCommand struct {
	CustomerID         uuid.UUID
	FallbackEmail      string
	RecipientName      string
	ShippingStreet     string
	ShippingCity       string
	ShippingCountry    string
	ShippingPostalCode string
	Items              []PlaceOrderLineRequest
}

type Store interface {
	GetCustomerByID(ctx context.Context, id uuid.UUID) (*orddomain.Customer, error)
	UpsertCustomer(ctx context.Context, c *orddomain.Customer) error

	GetOrderByID(ctx context.Context, id uuid.UUID) (*orddomain.Order, error)
	InsertOrderWithOptionalCustomer(ctx context.Context, newCustomer *orddomain.Customer, order *orddomain.Order) error
	SaveOrder(ctx context.Context, order *orddomain.Order) error

	QueryOrderByID(ctx context.Context, id uuid.UUID) (*OrderResponse, error)
	QueryOrders(ctx context.Context, customerID *uuid.UUID, status string, page, pageSize int) (application.PagedList[OrderResponse], error)
	QueryOrdersOverview(ctx context.Context) (OrdersOverviewResponse, error)
}

type Service struct {
	store     Store
	catalog   publicapi.CatalogPublicAPI
	clock     application.Clock
	eventBus  application.EventBus
}

func NewService(store Store, catalog publicapi.CatalogPublicAPI, clock application.Clock, eventBus application.EventBus) *Service {
	return &Service{
		store:    store,
		catalog:  catalog,
		clock:    clock,
		eventBus: eventBus,
	}
}

func (s *Service) PlaceOrder(ctx context.Context, cmd PlaceOrderCommand) (domain.Result[uuid.UUID], error) {
	var verrs []domain.Error
	if cmd.CustomerID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("CustomerId.Invalid", "CustomerId is required."))
	}
	if strings.TrimSpace(cmd.ShippingStreet) == "" || len(strings.TrimSpace(cmd.ShippingStreet)) > 250 {
		verrs = append(verrs, domain.NewValidationFieldError("ShippingStreet.Invalid", "ShippingStreet is required and up to 250 characters."))
	}
	if strings.TrimSpace(cmd.ShippingCity) == "" || len(strings.TrimSpace(cmd.ShippingCity)) > 100 {
		verrs = append(verrs, domain.NewValidationFieldError("ShippingCity.Invalid", "ShippingCity is required and up to 100 characters."))
	}
	if strings.TrimSpace(cmd.ShippingCountry) == "" || len(strings.TrimSpace(cmd.ShippingCountry)) > 100 {
		verrs = append(verrs, domain.NewValidationFieldError("ShippingCountry.Invalid", "ShippingCountry is required and up to 100 characters."))
	}
	if strings.TrimSpace(cmd.ShippingPostalCode) == "" || len(strings.TrimSpace(cmd.ShippingPostalCode)) > 30 {
		verrs = append(verrs, domain.NewValidationFieldError("ShippingPostalCode.Invalid", "ShippingPostalCode is required and up to 30 characters."))
	}
	if len(cmd.Items) == 0 {
		verrs = append(verrs, domain.NewValidationFieldError("Items.Empty", "At least one order line item is required."))
	}
	for _, item := range cmd.Items {
		if item.ProductID == uuid.Nil {
			verrs = append(verrs, domain.NewValidationFieldError("Items.ProductId.Invalid", "ProductId is required."))
		}
		if item.Quantity <= 0 || item.Quantity > 10_000 {
			verrs = append(verrs, domain.NewValidationFieldError("Items.Quantity.Invalid", "Quantity must be between 1 and 10,000."))
		}
	}
	if len(verrs) > 0 {
		return domain.Failure[uuid.UUID](domain.NewValidation(verrs...)), nil
	}

	now := s.clock.NowUTC()
	customer, err := s.store.GetCustomerByID(ctx, cmd.CustomerID)
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}

	var fallbackCustomer *orddomain.Customer
	if customer == nil {
		if strings.TrimSpace(cmd.FallbackEmail) == "" {
			return domain.Failure[uuid.UUID](orddomain.ErrCustomerNotFound(cmd.CustomerID)), nil
		}
		fbName := strings.TrimSpace(cmd.RecipientName)
		if fbName == "" {
			fbName = strings.Split(cmd.FallbackEmail, "@")[0]
		}
		fallbackCustomer = orddomain.CreateCustomer(cmd.CustomerID, cmd.FallbackEmail, fbName, "", now)
		customer = fallbackCustomer
	}

	// Consolidate duplicate product lines preserving insertion order.
	consolidatedOrder := make([]uuid.UUID, 0, len(cmd.Items))
	qtyByProduct := make(map[uuid.UUID]int, len(cmd.Items))
	for _, item := range cmd.Items {
		if _, seen := qtyByProduct[item.ProductID]; !seen {
			consolidatedOrder = append(consolidatedOrder, item.ProductID)
		}
		qtyByProduct[item.ProductID] += item.Quantity
	}

	products, err := s.catalog.GetActiveProductsByIDs(ctx, consolidatedOrder)
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}

	snapshots := make([]orddomain.OrderLineSnapshot, 0, len(consolidatedOrder))
	orderCurrency := ""
	for _, pid := range consolidatedOrder {
		prod, ok := products[pid]
		if !ok {
			return domain.Failure[uuid.UUID](orddomain.ErrProductUnavailable(pid)), nil
		}
		if orderCurrency == "" {
			orderCurrency = prod.Currency
		} else if !strings.EqualFold(orderCurrency, prod.Currency) {
			return domain.Failure[uuid.UUID](orddomain.ErrMixedCurrencies), nil
		}
		snapshots = append(snapshots, orddomain.OrderLineSnapshot{
			ProductID:   prod.ProductID,
			SKU:         prod.SKU,
			ProductName: prod.Name,
			Quantity:    qtyByProduct[pid],
			UnitPrice:   prod.UnitPrice,
		})
	}
	if orderCurrency == "" {
		orderCurrency = "USD"
	}

	created := orddomain.CreateOrder(
		customer.ID,
		customer.FullName(),
		cmd.RecipientName,
		customer.Email,
		cmd.ShippingStreet,
		cmd.ShippingCity,
		cmd.ShippingCountry,
		cmd.ShippingPostalCode,
		orderCurrency,
		snapshots,
		now,
	)
	if created.IsFailure() {
		return domain.Failure[uuid.UUID](created.Error()), nil
	}

	if err := s.store.InsertOrderWithOptionalCustomer(ctx, fallbackCustomer, created.Value()); err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	return domain.Success(created.Value().ID), nil
}

func (s *Service) CancelOrder(ctx context.Context, orderID uuid.UUID, reason string) (domain.Result[struct{}], error) {
	var verrs []domain.Error
	if orderID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("OrderId.Invalid", "OrderId is required."))
	}
	if len(reason) > 500 {
		verrs = append(verrs, domain.NewValidationFieldError("Reason.Invalid", "Reason must not exceed 500 characters."))
	}
	if len(verrs) > 0 {
		return domain.FailureUnit(domain.NewValidation(verrs...)), nil
	}

	order, err := s.store.GetOrderByID(ctx, orderID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if order == nil {
		return domain.FailureUnit(orddomain.ErrOrderNotFound(orderID)), nil
	}

	res := order.Cancel(reason, s.clock.NowUTC())
	if res.IsFailure() {
		return res, nil
	}
	if err := s.store.SaveOrder(ctx, order); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}

func (s *Service) GetOrderByID(ctx context.Context, orderID uuid.UUID) (domain.Result[OrderResponse], error) {
	resp, err := s.store.QueryOrderByID(ctx, orderID)
	if err != nil {
		return domain.Result[OrderResponse]{}, err
	}
	if resp == nil {
		return domain.Failure[OrderResponse](orddomain.ErrOrderNotFound(orderID)), nil
	}
	return domain.Success(*resp), nil
}

func (s *Service) GetOrders(ctx context.Context, customerID *uuid.UUID, status string, page, pageSize int) (domain.Result[application.PagedList[OrderResponse]], error) {
	if page < 1 {
		page = 1
	}
	if pageSize < 1 {
		pageSize = 1
	}
	if pageSize > 100 {
		pageSize = 100
	}
	paged, err := s.store.QueryOrders(ctx, customerID, status, page, pageSize)
	if err != nil {
		return domain.Result[application.PagedList[OrderResponse]]{}, err
	}
	return domain.Success(paged), nil
}

func (s *Service) GetOrdersOverview(ctx context.Context) (domain.Result[OrdersOverviewResponse], error) {
	ov, err := s.store.QueryOrdersOverview(ctx)
	if err != nil {
		return domain.Result[OrdersOverviewResponse]{}, err
	}
	return domain.Success(ov), nil
}

// Outbox DomainEvent -> IntegrationEvent handlers

func (s *Service) HandleOrderPlacedDomainEvent(ctx context.Context, evt orddomain.OrderPlacedDomainEvent) error {
	items := make([]ordie.OrderLineItemContract, 0, len(evt.Items))
	for _, i := range evt.Items {
		items = append(items, ordie.OrderLineItemContract{
			ProductID:   i.ProductID,
			SKU:         i.SKU,
			ProductName: i.ProductName,
			Quantity:    i.Quantity,
			UnitPrice:   i.UnitPrice,
		})
	}
	return s.eventBus.Publish(ctx, ordie.OrderPlacedIntegrationEvent{
		ID:                 evt.ID,
		OccurredAtUTC:      evt.OccurredAtUTC,
		OrderID:            evt.OrderID,
		OrderNumber:        evt.OrderNumber,
		CustomerID:         evt.CustomerID,
		CustomerName:       evt.CustomerName,
		CustomerEmail:      evt.CustomerEmail,
		ShippingStreet:     evt.ShippingStreet,
		ShippingCity:       evt.ShippingCity,
		ShippingCountry:    evt.ShippingCountry,
		ShippingPostalCode: evt.ShippingPostalCode,
		Items:              items,
	})
}

func (s *Service) HandleOrderCancelledDomainEvent(ctx context.Context, evt orddomain.OrderCancelledDomainEvent) error {
	return s.eventBus.Publish(ctx, ordie.OrderCancelledIntegrationEvent{
		ID:            evt.ID,
		OccurredAtUTC: evt.OccurredAtUTC,
		OrderID:       evt.OrderID,
		OrderNumber:   evt.OrderNumber,
		Reason:        evt.Reason,
	})
}

// Inbound IntegrationEvent handlers

func (s *Service) OnUserRegistered(ctx context.Context, evt usersie.UserRegisteredIntegrationEvent) error {
	existing, err := s.store.GetCustomerByID(ctx, evt.UserID)
	if err != nil {
		return err
	}
	if existing == nil {
		c := orddomain.CreateCustomer(evt.UserID, evt.Email, evt.FirstName, evt.LastName, s.clock.NowUTC())
		return s.store.UpsertCustomer(ctx, c)
	}
	existing.UpdateName(evt.FirstName, evt.LastName)
	return s.store.UpsertCustomer(ctx, existing)
}

func (s *Service) OnUserProfileUpdated(ctx context.Context, evt usersie.UserProfileUpdatedIntegrationEvent) error {
	existing, err := s.store.GetCustomerByID(ctx, evt.UserID)
	if err != nil {
		return err
	}
	if existing == nil {
		return nil
	}
	existing.UpdateName(evt.FirstName, evt.LastName)
	return s.store.UpsertCustomer(ctx, existing)
}

func (s *Service) OnOrderStockReserved(ctx context.Context, evt invie.OrderStockReservedIntegrationEvent) error {
	order, err := s.store.GetOrderByID(ctx, evt.OrderID)
	if err != nil || order == nil {
		return err
	}
	order.ConfirmStock(s.clock.NowUTC())
	return s.store.SaveOrder(ctx, order)
}

func (s *Service) OnOrderStockRejected(ctx context.Context, evt invie.OrderStockRejectedIntegrationEvent) error {
	order, err := s.store.GetOrderByID(ctx, evt.OrderID)
	if err != nil || order == nil {
		return err
	}
	order.RejectNoStock(evt.Reason, s.clock.NowUTC())
	return s.store.SaveOrder(ctx, order)
}

func (s *Service) OnShipmentDispatched(ctx context.Context, evt shpie.ShipmentDispatchedIntegrationEvent) error {
	order, err := s.store.GetOrderByID(ctx, evt.OrderID)
	if err != nil || order == nil {
		return err
	}
	order.MarkShipped(evt.Carrier, evt.TrackingCode, s.clock.NowUTC())
	return s.store.SaveOrder(ctx, order)
}

func (s *Service) OnShipmentDelivered(ctx context.Context, evt shpie.ShipmentDeliveredIntegrationEvent) error {
	order, err := s.store.GetOrderByID(ctx, evt.OrderID)
	if err != nil || order == nil {
		return err
	}
	order.MarkDelivered(s.clock.NowUTC())
	return s.store.SaveOrder(ctx, order)
}
