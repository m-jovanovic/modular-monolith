package integrationevents

import (
	"time"

	"github.com/google/uuid"
)

const (
	EventNameOrderPlaced    = "OrderPlacedIntegrationEvent"
	EventNameOrderCancelled = "OrderCancelledIntegrationEvent"
)

type OrderLineItemContract struct {
	ProductID   uuid.UUID `json:"productId"`
	SKU         string    `json:"sku"`
	ProductName string    `json:"productName"`
	Quantity    int       `json:"quantity"`
	UnitPrice   float64   `json:"unitPrice"`
}

type OrderPlacedIntegrationEvent struct {
	ID                 uuid.UUID               `json:"id"`
	OccurredAtUTC      time.Time               `json:"occurredOnUtc"`
	OrderID            uuid.UUID               `json:"orderId"`
	OrderNumber        string                  `json:"orderNumber"`
	CustomerID         uuid.UUID               `json:"customerId"`
	CustomerName       string                  `json:"customerName"`
	CustomerEmail      string                  `json:"customerEmail"`
	ShippingStreet     string                  `json:"shippingStreet"`
	ShippingCity       string                  `json:"shippingCity"`
	ShippingCountry    string                  `json:"shippingCountry"`
	ShippingPostalCode string                  `json:"shippingPostalCode"`
	Items              []OrderLineItemContract `json:"items"`
}

func (e OrderPlacedIntegrationEvent) EventID() uuid.UUID       { return e.ID }
func (e OrderPlacedIntegrationEvent) OccurredOnUTC() time.Time { return e.OccurredAtUTC }
func (e OrderPlacedIntegrationEvent) EventTypeName() string    { return EventNameOrderPlaced }

type OrderCancelledIntegrationEvent struct {
	ID            uuid.UUID `json:"id"`
	OccurredAtUTC time.Time `json:"occurredOnUtc"`
	OrderID       uuid.UUID `json:"orderId"`
	OrderNumber   string    `json:"orderNumber"`
	Reason        string    `json:"reason"`
}

func (e OrderCancelledIntegrationEvent) EventID() uuid.UUID       { return e.ID }
func (e OrderCancelledIntegrationEvent) OccurredOnUTC() time.Time { return e.OccurredAtUTC }
func (e OrderCancelledIntegrationEvent) EventTypeName() string    { return EventNameOrderCancelled }
