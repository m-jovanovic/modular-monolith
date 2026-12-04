package rejectorderstock

import (
	"context"

	invie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/integrationevents"
)

type OrderStockRejectedIntegrationEventHandler struct {
	handler *Handler
}

func NewOrderStockRejectedIntegrationEventHandler(handler *Handler) *OrderStockRejectedIntegrationEventHandler {
	return &OrderStockRejectedIntegrationEventHandler{handler: handler}
}

func (h *OrderStockRejectedIntegrationEventHandler) Handle(ctx context.Context, evt invie.OrderStockRejectedIntegrationEvent) error {
	return h.handler.Handle(ctx, Command{OrderID: evt.OrderID, Reason: evt.Reason})
}
