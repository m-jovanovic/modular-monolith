package placeorder

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	orddomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/domain"
	ordie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/integrationevents"
)

type DomainEventHandler struct {
	eventBus application.EventBus
}

func NewDomainEventHandler(eventBus application.EventBus) *DomainEventHandler {
	return &DomainEventHandler{eventBus: eventBus}
}

func (h *DomainEventHandler) Handle(ctx context.Context, evt orddomain.OrderPlacedDomainEvent) error {
	items := make([]ordie.OrderLineItemContract, 0, len(evt.Items))
	for _, i := range evt.Items {
		items = append(items, ordie.OrderLineItemContract{
			ProductID:   i.ProductID,
			SKU:         i.SKU,
			ProductName: i.ProductName,
			Quantity:    i.Quantity,
			UnitPrice:   i.UnitPrice,
		})
	}
	return h.eventBus.Publish(ctx, ordie.OrderPlacedIntegrationEvent{
		ID:                 evt.ID,
		OccurredAtUTC:      evt.OccurredAtUTC,
		OrderID:            evt.OrderID,
		OrderNumber:        evt.OrderNumber,
		CustomerID:         evt.CustomerID,
		RecipientName:      evt.RecipientName,
		CustomerName:       evt.CustomerName,
		CustomerEmail:      evt.CustomerEmail,
		ShippingStreet:     evt.ShippingStreet,
		ShippingCity:       evt.ShippingCity,
		ShippingCountry:    evt.ShippingCountry,
		ShippingPostalCode: evt.ShippingPostalCode,
		Items:              items,
	})
}
