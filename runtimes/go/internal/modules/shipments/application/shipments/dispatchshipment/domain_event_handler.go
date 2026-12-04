package dispatchshipment

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
	shpie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/integrationevents"
)

type DomainEventHandler struct {
	eventBus application.EventBus
}

func NewDomainEventHandler(eventBus application.EventBus) *DomainEventHandler {
	return &DomainEventHandler{eventBus: eventBus}
}

func (h *DomainEventHandler) Handle(ctx context.Context, evt shpdomain.ShipmentDispatchedDomainEvent) error {
	return h.eventBus.Publish(ctx, shpie.ShipmentDispatchedIntegrationEvent{
		ID:             evt.ID,
		OccurredAtUTC:  evt.OccurredAtUTC,
		ShipmentID:     evt.ShipmentID,
		ShipmentNumber: evt.ShipmentNumber,
		OrderID:        evt.OrderID,
		Carrier:        evt.Carrier,
		TrackingCode:   evt.TrackingCode,
	})
}
