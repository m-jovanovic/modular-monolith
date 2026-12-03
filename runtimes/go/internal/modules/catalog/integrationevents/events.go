package integrationevents

import (
	"time"

	"github.com/google/uuid"
)

const (
	EventNameProductPublished    = "ProductPublishedIntegrationEvent"
	EventNameProductPriceUpdated = "ProductPriceUpdatedIntegrationEvent"
	EventNameProductDiscontinued = "ProductDiscontinuedIntegrationEvent"
)

type ProductPublishedIntegrationEvent struct {
	ID                   uuid.UUID `json:"id"`
	OccurredAtUTC        time.Time `json:"occurredOnUtc"`
	ProductID            uuid.UUID `json:"productId"`
	SKU                  string    `json:"sku"`
	Name                 string    `json:"name"`
	UnitPrice            float64   `json:"unitPrice"`
	Currency             string    `json:"currency"`
	InitialStockQuantity int       `json:"initialStockQuantity"`
	ReorderThreshold     int       `json:"reorderThreshold"`
}

func (e ProductPublishedIntegrationEvent) EventID() uuid.UUID       { return e.ID }
func (e ProductPublishedIntegrationEvent) OccurredOnUTC() time.Time { return e.OccurredAtUTC }
func (e ProductPublishedIntegrationEvent) EventTypeName() string    { return EventNameProductPublished }

type ProductPriceUpdatedIntegrationEvent struct {
	ID                uuid.UUID `json:"id"`
	OccurredAtUTC     time.Time `json:"occurredOnUtc"`
	ProductID         uuid.UUID `json:"productId"`
	SKU               string    `json:"sku"`
	PreviousUnitPrice float64   `json:"previousUnitPrice"`
	NewUnitPrice      float64   `json:"newUnitPrice"`
	Currency          string    `json:"currency"`
}

func (e ProductPriceUpdatedIntegrationEvent) EventID() uuid.UUID       { return e.ID }
func (e ProductPriceUpdatedIntegrationEvent) OccurredOnUTC() time.Time { return e.OccurredAtUTC }
func (e ProductPriceUpdatedIntegrationEvent) EventTypeName() string    { return EventNameProductPriceUpdated }

type ProductDiscontinuedIntegrationEvent struct {
	ID            uuid.UUID `json:"id"`
	OccurredAtUTC time.Time `json:"occurredOnUtc"`
	ProductID     uuid.UUID `json:"productId"`
	SKU           string    `json:"sku"`
}

func (e ProductDiscontinuedIntegrationEvent) EventID() uuid.UUID       { return e.ID }
func (e ProductDiscontinuedIntegrationEvent) OccurredOnUTC() time.Time { return e.OccurredAtUTC }
func (e ProductDiscontinuedIntegrationEvent) EventTypeName() string    { return EventNameProductDiscontinued }
