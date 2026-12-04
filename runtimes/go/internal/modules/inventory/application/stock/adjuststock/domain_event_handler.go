package adjuststock

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
	invie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/integrationevents"
)

type LowStockDetectedDomainEventHandler struct {
	eventBus application.EventBus
}

func NewLowStockDetectedDomainEventHandler(eventBus application.EventBus) *LowStockDetectedDomainEventHandler {
	return &LowStockDetectedDomainEventHandler{eventBus: eventBus}
}

func (h *LowStockDetectedDomainEventHandler) Handle(ctx context.Context, evt invdomain.LowStockDetectedDomainEvent) error {
	return h.eventBus.Publish(ctx, invie.LowStockDetectedIntegrationEvent{
		ID:                evt.ID,
		OccurredAtUTC:     evt.OccurredAtUTC,
		ProductID:         evt.ProductID,
		SKU:               evt.SKU,
		ProductName:       evt.ProductName,
		AvailableQuantity: evt.AvailableQuantity,
		ReorderThreshold:  evt.ReorderThreshold,
	})
}
