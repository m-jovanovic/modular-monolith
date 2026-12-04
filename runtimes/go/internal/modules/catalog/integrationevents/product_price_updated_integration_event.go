package integrationevents

import (
	"time"

	"github.com/google/uuid"
)

const EventNameProductPriceUpdated = "ProductPriceUpdatedIntegrationEvent"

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
