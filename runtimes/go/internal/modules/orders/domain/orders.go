package domain

import (
	"fmt"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

type OrderStatus string

const (
	OrderStatusPendingStock  OrderStatus = "PendingStock"
	OrderStatusConfirmed     OrderStatus = "Confirmed"
	OrderStatusShipped       OrderStatus = "Shipped"
	OrderStatusDelivered     OrderStatus = "Delivered"
	OrderStatusStockRejected OrderStatus = "StockRejected"
	OrderStatusCancelled     OrderStatus = "Cancelled"
)

const (
	EventTypeOrderPlaced    = "OrderPlacedDomainEvent"
	EventTypeOrderCancelled = "OrderCancelledDomainEvent"
)

type OrderLineSnapshot struct {
	ProductID   uuid.UUID `json:"productId"`
	SKU         string    `json:"sku"`
	ProductName string    `json:"productName"`
	Quantity    int       `json:"quantity"`
	UnitPrice   float64   `json:"unitPrice"`
}

type OrderPlacedDomainEvent struct {
	domain.BaseDomainEvent
	OrderID            uuid.UUID           `json:"orderId"`
	OrderNumber        string              `json:"orderNumber"`
	CustomerID         uuid.UUID           `json:"customerId"`
	CustomerName       string              `json:"customerName"`
	CustomerEmail      string              `json:"customerEmail"`
	ShippingStreet     string              `json:"shippingStreet"`
	ShippingCity       string              `json:"shippingCity"`
	ShippingCountry    string              `json:"shippingCountry"`
	ShippingPostalCode string              `json:"shippingPostalCode"`
	Items              []OrderLineSnapshot `json:"items"`
}

type OrderCancelledDomainEvent struct {
	domain.BaseDomainEvent
	OrderID     uuid.UUID `json:"orderId"`
	OrderNumber string    `json:"orderNumber"`
	Reason      string    `json:"reason"`
}

func ErrOrderNotFound(id uuid.UUID) domain.Error {
	return domain.NewNotFound("Orders.NotFound", fmt.Sprintf("Order '%s' was not found.", id))
}

func ErrCustomerNotFound(id uuid.UUID) domain.Error {
	return domain.NewNotFound("Orders.CustomerNotFound", fmt.Sprintf("Customer '%s' has not been registered in Orders.", id))
}

func ErrProductUnavailable(productID uuid.UUID) domain.Error {
	return domain.NewProblem("Orders.ProductUnavailable", fmt.Sprintf("Product '%s' is not active in the catalog.", productID))
}

func ErrCannotCancelInStatus(status OrderStatus) domain.Error {
	return domain.NewConflict("Orders.CannotCancel", fmt.Sprintf("Order in status '%s' cannot be cancelled.", status))
}

var (
	ErrEmptyOrder      = domain.NewProblem("Orders.EmptyItems", "An order must contain at least one line item.")
	ErrMixedCurrencies = domain.NewProblem("Orders.MixedCurrencies", "All items in an order must share the same currency.")
)

type Customer struct {
	ID           uuid.UUID
	Email        string
	FirstName    string
	LastName     string
	CreatedAtUTC time.Time
}

func CreateCustomer(id uuid.UUID, email, firstName, lastName string, now time.Time) *Customer {
	return &Customer{
		ID:           id,
		Email:        strings.ToLower(strings.TrimSpace(email)),
		FirstName:    strings.TrimSpace(firstName),
		LastName:     strings.TrimSpace(lastName),
		CreatedAtUTC: now.UTC(),
	}
}

func (c *Customer) FullName() string {
	return strings.TrimSpace(c.FirstName + " " + c.LastName)
}

func (c *Customer) UpdateName(firstName, lastName string) {
	c.FirstName = strings.TrimSpace(firstName)
	c.LastName = strings.TrimSpace(lastName)
}

type OrderItem struct {
	ID          uuid.UUID
	OrderID     uuid.UUID
	ProductID   uuid.UUID
	SKU         string
	ProductName string
	Quantity    int
	UnitPrice   float64
	LineTotal   float64
}

type Order struct {
	domain.Aggregate
	ID                 uuid.UUID
	OrderNumber        string
	CustomerID         uuid.UUID
	CustomerName       string
	CustomerEmail      string
	ShippingStreet     string
	ShippingCity       string
	ShippingCountry    string
	ShippingPostalCode string
	Currency           string
	TotalAmount        float64
	Status             OrderStatus
	Carrier            *string
	TrackingCode       *string
	RejectionReason    *string
	CancellationReason *string
	CreatedAtUTC       time.Time
	UpdatedAtUTC       time.Time
	Items              []OrderItem
}

func CreateOrder(
	customerID uuid.UUID,
	customerName, recipientName, customerEmail string,
	street, city, country, postal, currency string,
	lineSnapshots []OrderLineSnapshot,
	now time.Time,
) domain.Result[*Order] {
	if len(lineSnapshots) == 0 {
		return domain.Failure[*Order](ErrEmptyOrder)
	}

	ts := now.UTC()
	orderID := uuid.New()
	shortToken := strings.ToUpper(strings.ReplaceAll(orderID.String(), "-", "")[:8])
	orderNumber := fmt.Sprintf("ORB-%s-%s", ts.Format("20060102"), shortToken)

	items := make([]OrderItem, 0, len(lineSnapshots))
	var total float64
	for _, sn := range lineSnapshots {
		unitRounded := domain.RoundMoney(sn.UnitPrice)
		lineTotal := domain.RoundMoney(unitRounded * float64(sn.Quantity))
		items = append(items, OrderItem{
			ID:          uuid.New(),
			OrderID:     orderID,
			ProductID:   sn.ProductID,
			SKU:         sn.SKU,
			ProductName: sn.ProductName,
			Quantity:    sn.Quantity,
			UnitPrice:   unitRounded,
			LineTotal:   lineTotal,
		})
		total += lineTotal
	}

	cleanCustomerName := strings.TrimSpace(customerName)
	shippingRecipient := strings.TrimSpace(recipientName)
	if shippingRecipient == "" {
		shippingRecipient = cleanCustomerName
	}

	order := &Order{
		ID:                 orderID,
		OrderNumber:        orderNumber,
		CustomerID:         customerID,
		CustomerName:       cleanCustomerName,
		CustomerEmail:      strings.ToLower(strings.TrimSpace(customerEmail)),
		ShippingStreet:     strings.TrimSpace(street),
		ShippingCity:       strings.TrimSpace(city),
		ShippingCountry:    strings.TrimSpace(country),
		ShippingPostalCode: strings.TrimSpace(postal),
		Currency:           strings.ToUpper(strings.TrimSpace(currency)),
		TotalAmount:        domain.RoundMoney(total),
		Status:             OrderStatusPendingStock,
		CreatedAtUTC:       ts,
		UpdatedAtUTC:       ts,
		Items:              items,
	}

	order.Raise(OrderPlacedDomainEvent{
		BaseDomainEvent: domain.BaseDomainEvent{
			ID:            uuid.New(),
			OccurredAtUTC: ts,
			Type:          EventTypeOrderPlaced,
		},
		OrderID:            order.ID,
		OrderNumber:        order.OrderNumber,
		CustomerID:         order.CustomerID,
		CustomerName:       shippingRecipient,
		CustomerEmail:      order.CustomerEmail,
		ShippingStreet:     order.ShippingStreet,
		ShippingCity:       order.ShippingCity,
		ShippingCountry:    order.ShippingCountry,
		ShippingPostalCode: order.ShippingPostalCode,
		Items:              lineSnapshots,
	})
	return domain.Success(order)
}

func (o *Order) ConfirmStock(now time.Time) {
	if o.Status != OrderStatusPendingStock {
		return
	}
	o.Status = OrderStatusConfirmed
	o.UpdatedAtUTC = now.UTC()
}

func (o *Order) RejectNoStock(reason string, now time.Time) {
	if o.Status != OrderStatusPendingStock {
		return
	}
	rc := reason
	o.Status = OrderStatusStockRejected
	o.RejectionReason = &rc
	o.UpdatedAtUTC = now.UTC()
}

func (o *Order) Cancel(reason string, now time.Time) domain.Result[struct{}] {
	if o.Status != OrderStatusPendingStock && o.Status != OrderStatusConfirmed {
		return domain.FailureUnit(ErrCannotCancelInStatus(o.Status))
	}
	cleanReason := strings.TrimSpace(reason)
	if cleanReason == "" {
		cleanReason = "Customer requested cancellation"
	}
	ts := now.UTC()
	o.Status = OrderStatusCancelled
	o.CancellationReason = &cleanReason
	o.UpdatedAtUTC = ts

	o.Raise(OrderCancelledDomainEvent{
		BaseDomainEvent: domain.BaseDomainEvent{
			ID:            uuid.New(),
			OccurredAtUTC: ts,
			Type:          EventTypeOrderCancelled,
		},
		OrderID:     o.ID,
		OrderNumber: o.OrderNumber,
		Reason:      cleanReason,
	})
	return domain.SuccessUnit()
}

func (o *Order) MarkShipped(carrier, trackingCode string, now time.Time) {
	if o.Status == OrderStatusCancelled || o.Status == OrderStatusStockRejected || o.Status == OrderStatusDelivered {
		return
	}
	c := carrier
	t := trackingCode
	o.Status = OrderStatusShipped
	o.Carrier = &c
	o.TrackingCode = &t
	o.UpdatedAtUTC = now.UTC()
}

func (o *Order) MarkDelivered(now time.Time) {
	if o.Status != OrderStatusShipped && o.Status != OrderStatusConfirmed {
		return
	}
	o.Status = OrderStatusDelivered
	o.UpdatedAtUTC = now.UTC()
}
