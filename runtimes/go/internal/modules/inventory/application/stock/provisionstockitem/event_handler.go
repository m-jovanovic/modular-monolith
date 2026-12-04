package provisionstockitem

import (
	"context"

	catie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/integrationevents"
)

type ProductPublishedIntegrationEventHandler struct {
	handler *Handler
}

func NewProductPublishedIntegrationEventHandler(handler *Handler) *ProductPublishedIntegrationEventHandler {
	return &ProductPublishedIntegrationEventHandler{handler: handler}
}

func (h *ProductPublishedIntegrationEventHandler) Handle(ctx context.Context, evt catie.ProductPublishedIntegrationEvent) error {
	return h.handler.Handle(ctx, Command{
		ProductID:        evt.ProductID,
		SKU:              evt.SKU,
		ProductName:      evt.Name,
		InitialQuantity:  evt.InitialStockQuantity,
		ReorderThreshold: evt.ReorderThreshold,
	})
}
