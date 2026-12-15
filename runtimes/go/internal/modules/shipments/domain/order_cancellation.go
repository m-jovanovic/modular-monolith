package domain

import (
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

const EventTypeOrderCancellationAccepted = "OrderCancellationAcceptedDomainEvent"

// OrderCancellationAcceptedDomainEvent is raised when Shipments accepts an order's cancellation.
type OrderCancellationAcceptedDomainEvent struct {
	domain.BaseDomainEvent
	OrderID     uuid.UUID `json:"orderId"`
	OrderNumber string    `json:"orderNumber"`
}

// OrderCancellation is the warehouse's answer to an order's cancellation, stored as the cancelled_orders tombstone.
// Shipments is the single place that decides between a cancellation and the start of fulfilment.
type OrderCancellation struct {
	domain.Aggregate
	OrderID uuid.UUID
}

// DecideOrderCancellation accepts the cancellation while the order's shipment is still pending (or not created yet),
// cancelling that shipment, and refuses it (nil) once picking has started.
func DecideOrderCancellation(orderID uuid.UUID, orderNumber string, shipment *Shipment, now time.Time) *OrderCancellation {
	if shipment != nil && shipment.CancelBeforeFulfilment(now).IsFailure() {
		return nil
	}
	cancellation := &OrderCancellation{OrderID: orderID}
	cancellation.Raise(OrderCancellationAcceptedDomainEvent{
		BaseDomainEvent: domain.BaseDomainEvent{
			ID:            uuid.Must(uuid.NewV7()),
			OccurredAtUTC: now.UTC(),
			Type:          EventTypeOrderCancellationAccepted,
		},
		OrderID:     orderID,
		OrderNumber: orderNumber,
	})
	return cancellation
}
