package releaseorderstock

import (
	"context"

	ordie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/integrationevents"
)

type OrderCancelledIntegrationEventHandler struct {
	handler *Handler
}

func NewOrderCancelledIntegrationEventHandler(handler *Handler) *OrderCancelledIntegrationEventHandler {
	return &OrderCancelledIntegrationEventHandler{handler: handler}
}

func (h *OrderCancelledIntegrationEventHandler) Handle(ctx context.Context, evt ordie.OrderCancelledIntegrationEvent) error {
	return h.handler.Handle(ctx, Command{
		OrderID:     evt.OrderID,
		OrderNumber: evt.OrderNumber,
	})
}
