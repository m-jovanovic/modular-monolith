package reserveorderstock

import (
	"context"

	ordie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/integrationevents"
)

type OrderPlacedIntegrationEventHandler struct {
	handler *Handler
}

func NewOrderPlacedIntegrationEventHandler(handler *Handler) *OrderPlacedIntegrationEventHandler {
	return &OrderPlacedIntegrationEventHandler{handler: handler}
}

func (h *OrderPlacedIntegrationEventHandler) Handle(ctx context.Context, evt ordie.OrderPlacedIntegrationEvent) error {
	lines := make([]ReserveOrderStockLine, 0, len(evt.Items))
	for _, i := range evt.Items {
		lines = append(lines, ReserveOrderStockLine{
			ProductID:   i.ProductID,
			SKU:         i.SKU,
			ProductName: i.ProductName,
			Quantity:    i.Quantity,
		})
	}
	recipientName := evt.RecipientName
	if recipientName == "" {
		recipientName = evt.CustomerName
	}
	return h.handler.Handle(ctx, Command{
		OrderID:            evt.OrderID,
		OrderNumber:        evt.OrderNumber,
		CustomerID:         &evt.CustomerID,
		RecipientName:      recipientName,
		ShippingStreet:     evt.ShippingStreet,
		ShippingCity:       evt.ShippingCity,
		ShippingCountry:    evt.ShippingCountry,
		ShippingPostalCode: evt.ShippingPostalCode,
		Lines:              lines,
	})
}
