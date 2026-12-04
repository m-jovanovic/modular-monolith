package publishproduct

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	catdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/domain"
	catie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/integrationevents"
)

type DomainEventHandler struct {
	eventBus application.EventBus
}

func NewDomainEventHandler(eventBus application.EventBus) *DomainEventHandler {
	return &DomainEventHandler{eventBus: eventBus}
}

func (h *DomainEventHandler) Handle(ctx context.Context, evt catdomain.ProductPublishedDomainEvent) error {
	return h.eventBus.Publish(ctx, catie.ProductPublishedIntegrationEvent{
		ID:                   evt.ID,
		OccurredAtUTC:        evt.OccurredAtUTC,
		ProductID:            evt.ProductID,
		SKU:                  evt.SKU,
		Name:                 evt.Name,
		UnitPrice:            evt.UnitPrice,
		Currency:             evt.Currency,
		InitialStockQuantity: evt.InitialStockQuantity,
		ReorderThreshold:     evt.ReorderThreshold,
	})
}
