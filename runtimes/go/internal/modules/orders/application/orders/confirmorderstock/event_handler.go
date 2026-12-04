package confirmorderstock

import (
	"context"

	invie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/integrationevents"
)

type OrderStockReservedIntegrationEventHandler struct {
	handler *Handler
}

func NewOrderStockReservedIntegrationEventHandler(handler *Handler) *OrderStockReservedIntegrationEventHandler {
	return &OrderStockReservedIntegrationEventHandler{handler: handler}
}

func (h *OrderStockReservedIntegrationEventHandler) Handle(ctx context.Context, evt invie.OrderStockReservedIntegrationEvent) error {
	return h.handler.Handle(ctx, Command{OrderID: evt.OrderID})
}
