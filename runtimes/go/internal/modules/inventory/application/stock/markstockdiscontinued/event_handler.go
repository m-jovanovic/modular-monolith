package markstockdiscontinued

import (
	"context"

	catie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/integrationevents"
)

type ProductDiscontinuedIntegrationEventHandler struct {
	handler *Handler
}

func NewProductDiscontinuedIntegrationEventHandler(handler *Handler) *ProductDiscontinuedIntegrationEventHandler {
	return &ProductDiscontinuedIntegrationEventHandler{handler: handler}
}

func (h *ProductDiscontinuedIntegrationEventHandler) Handle(ctx context.Context, evt catie.ProductDiscontinuedIntegrationEvent) error {
	return h.handler.Handle(ctx, Command{ProductID: evt.ProductID})
}
