package markordershipped

import (
	"context"

	shpie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/integrationevents"
)

type ShipmentDispatchedIntegrationEventHandler struct {
	handler *Handler
}

func NewShipmentDispatchedIntegrationEventHandler(handler *Handler) *ShipmentDispatchedIntegrationEventHandler {
	return &ShipmentDispatchedIntegrationEventHandler{handler: handler}
}

func (h *ShipmentDispatchedIntegrationEventHandler) Handle(ctx context.Context, evt shpie.ShipmentDispatchedIntegrationEvent) error {
	return h.handler.Handle(ctx, Command{
		OrderID:      evt.OrderID,
		Carrier:      evt.Carrier,
		TrackingCode: evt.TrackingCode,
	})
}
