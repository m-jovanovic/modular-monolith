package discontinueproduct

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

func (h *DomainEventHandler) Handle(ctx context.Context, evt catdomain.ProductDiscontinuedDomainEvent) error {
	return h.eventBus.Publish(ctx, catie.ProductDiscontinuedIntegrationEvent{
		ID:            evt.ID,
		OccurredAtUTC: evt.OccurredAtUTC,
		ProductID:     evt.ProductID,
		SKU:           evt.SKU,
	})
}
