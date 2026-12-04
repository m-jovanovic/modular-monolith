package markorderdelivered

import (
	"context"

	shpie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/integrationevents"
)

type ShipmentDeliveredIntegrationEventHandler struct {
	handler *Handler
}

func NewShipmentDeliveredIntegrationEventHandler(handler *Handler) *ShipmentDeliveredIntegrationEventHandler {
	return &ShipmentDeliveredIntegrationEventHandler{handler: handler}
}

func (h *ShipmentDeliveredIntegrationEventHandler) Handle(ctx context.Context, evt shpie.ShipmentDeliveredIntegrationEvent) error {
	return h.handler.Handle(ctx, Command{OrderID: evt.OrderID})
}
