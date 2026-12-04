package createshipmentfororder

import (
	"context"

	invie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/integrationevents"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
)

type OrderStockReservedIntegrationEventHandler struct {
	handler *Handler
}

func NewOrderStockReservedIntegrationEventHandler(handler *Handler) *OrderStockReservedIntegrationEventHandler {
	return &OrderStockReservedIntegrationEventHandler{handler: handler}
}

func (h *OrderStockReservedIntegrationEventHandler) Handle(ctx context.Context, evt invie.OrderStockReservedIntegrationEvent) error {
	items := make([]shpdomain.ShipmentItemInput, 0, len(evt.ReservedItems))
	for _, i := range evt.ReservedItems {
		items = append(items, shpdomain.ShipmentItemInput{
			ProductID:   i.ProductID,
			SKU:         i.SKU,
			ProductName: i.ProductName,
			Quantity:    i.Quantity,
		})
	}

	return h.handler.Handle(ctx, Command{
		OrderID:            evt.OrderID,
		OrderNumber:        evt.OrderNumber,
		CustomerID:         evt.CustomerID,
		RecipientName:      evt.RecipientName,
		ShippingStreet:     evt.ShippingStreet,
		ShippingCity:       evt.ShippingCity,
		ShippingCountry:    evt.ShippingCountry,
		ShippingPostalCode: evt.ShippingPostalCode,
		Items:              items,
	})
}
