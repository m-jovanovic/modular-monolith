package reserveorderstock

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
	invie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/integrationevents"
)

type OrderStockReservedDomainEventHandler struct {
	eventBus application.EventBus
}

func NewOrderStockReservedDomainEventHandler(eventBus application.EventBus) *OrderStockReservedDomainEventHandler {
	return &OrderStockReservedDomainEventHandler{eventBus: eventBus}
}

func (h *OrderStockReservedDomainEventHandler) Handle(ctx context.Context, evt invdomain.OrderStockReservedDomainEvent) error {
	lines := make([]invie.ReservedOrderLineContract, 0, len(evt.ReservedItems))
	for _, i := range evt.ReservedItems {
		lines = append(lines, invie.ReservedOrderLineContract{
			ProductID:   i.ProductID,
			SKU:         i.SKU,
			ProductName: i.ProductName,
			Quantity:    i.Quantity,
		})
	}
	return h.eventBus.Publish(ctx, invie.OrderStockReservedIntegrationEvent{
		ID:                 evt.ID,
		OccurredAtUTC:      evt.OccurredAtUTC,
		OrderID:            evt.OrderID,
		OrderNumber:        evt.OrderNumber,
		CustomerID:         evt.CustomerID,
		RecipientName:      evt.RecipientName,
		ShippingStreet:     evt.ShippingStreet,
		ShippingCity:       evt.ShippingCity,
		ShippingCountry:    evt.ShippingCountry,
		ShippingPostalCode: evt.ShippingPostalCode,
		ReservedItems:      lines,
	})
}

type OrderStockRejectedDomainEventHandler struct {
	eventBus application.EventBus
}

func NewOrderStockRejectedDomainEventHandler(eventBus application.EventBus) *OrderStockRejectedDomainEventHandler {
	return &OrderStockRejectedDomainEventHandler{eventBus: eventBus}
}

func (h *OrderStockRejectedDomainEventHandler) Handle(ctx context.Context, evt invdomain.OrderStockRejectedDomainEvent) error {
	return h.eventBus.Publish(ctx, invie.OrderStockRejectedIntegrationEvent{
		ID:            evt.ID,
		OccurredAtUTC: evt.OccurredAtUTC,
		OrderID:       evt.OrderID,
		OrderNumber:   evt.OrderNumber,
		Reason:        evt.Reason,
	})
}
