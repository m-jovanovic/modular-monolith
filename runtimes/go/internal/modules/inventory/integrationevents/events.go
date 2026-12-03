package integrationevents

import (
	"time"

	"github.com/google/uuid"
)

const (
	EventNameOrderStockReserved = "OrderStockReservedIntegrationEvent"
	EventNameOrderStockRejected = "OrderStockRejectedIntegrationEvent"
	EventNameLowStockDetected   = "LowStockDetectedIntegrationEvent"
)

type ReservedOrderLineContract struct {
	ProductID   uuid.UUID `json:"productId"`
	SKU         string    `json:"sku"`
	ProductName string    `json:"productName"`
	Quantity    int       `json:"quantity"`
}

type OrderStockReservedIntegrationEvent struct {
	ID                 uuid.UUID                   `json:"id"`
	OccurredAtUTC      time.Time                   `json:"occurredOnUtc"`
	OrderID            uuid.UUID                   `json:"orderId"`
	OrderNumber        string                      `json:"orderNumber"`
	RecipientName      string                      `json:"recipientName"`
	ShippingStreet     string                      `json:"shippingStreet"`
	ShippingCity       string                      `json:"shippingCity"`
	ShippingCountry    string                      `json:"shippingCountry"`
	ShippingPostalCode string                      `json:"shippingPostalCode"`
	ReservedItems      []ReservedOrderLineContract `json:"reservedItems"`
}

func (e OrderStockReservedIntegrationEvent) EventID() uuid.UUID       { return e.ID }
func (e OrderStockReservedIntegrationEvent) OccurredOnUTC() time.Time { return e.OccurredAtUTC }
func (e OrderStockReservedIntegrationEvent) EventTypeName() string    { return EventNameOrderStockReserved }

type OrderStockRejectedIntegrationEvent struct {
	ID            uuid.UUID `json:"id"`
	OccurredAtUTC time.Time `json:"occurredOnUtc"`
	OrderID       uuid.UUID `json:"orderId"`
	OrderNumber   string    `json:"orderNumber"`
	Reason        string    `json:"reason"`
}

func (e OrderStockRejectedIntegrationEvent) EventID() uuid.UUID       { return e.ID }
func (e OrderStockRejectedIntegrationEvent) OccurredOnUTC() time.Time { return e.OccurredAtUTC }
func (e OrderStockRejectedIntegrationEvent) EventTypeName() string    { return EventNameOrderStockRejected }

type LowStockDetectedIntegrationEvent struct {
	ID                uuid.UUID `json:"id"`
	OccurredAtUTC     time.Time `json:"occurredOnUtc"`
	ProductID         uuid.UUID `json:"productId"`
	SKU               string    `json:"sku"`
	ProductName       string    `json:"productName"`
	AvailableQuantity int       `json:"availableQuantity"`
	ReorderThreshold  int       `json:"reorderThreshold"`
}

func (e LowStockDetectedIntegrationEvent) EventID() uuid.UUID       { return e.ID }
func (e LowStockDetectedIntegrationEvent) OccurredOnUTC() time.Time { return e.OccurredAtUTC }
func (e LowStockDetectedIntegrationEvent) EventTypeName() string    { return EventNameLowStockDetected }
