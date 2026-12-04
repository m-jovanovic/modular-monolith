package domain

import (
	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

const EventTypeProductPriceUpdated = "ProductPriceUpdatedDomainEvent"

type ProductPriceUpdatedDomainEvent struct {
	domain.BaseDomainEvent
	ProductID         uuid.UUID `json:"productId"`
	SKU               string    `json:"sku"`
	PreviousUnitPrice float64   `json:"previousUnitPrice"`
	NewUnitPrice      float64   `json:"newUnitPrice"`
	Currency          string    `json:"currency"`
}
