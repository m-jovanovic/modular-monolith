package contracts

import (
	"time"

	"github.com/google/uuid"
)

const EventNameOrderCancellationAccepted = "OrderCancellationAcceptedIntegrationEvent"

// OrderCancellationAcceptedIntegrationEvent tells Orders and Inventory that Shipments accepted an order's
// cancellation: its shipment had not been picked (or did not exist yet), and none will be. Inventory releases the
// reserved stock only on this event.
type OrderCancellationAcceptedIntegrationEvent struct {
	ID            uuid.UUID `json:"id"`
	OccurredAtUTC time.Time `json:"occurredOnUtc"`
	OrderID       uuid.UUID `json:"orderId"`
	OrderNumber   string    `json:"orderNumber"`
}

func (e OrderCancellationAcceptedIntegrationEvent) EventID() uuid.UUID       { return e.ID }
func (e OrderCancellationAcceptedIntegrationEvent) OccurredOnUTC() time.Time { return e.OccurredAtUTC }
func (e OrderCancellationAcceptedIntegrationEvent) EventTypeName() string {
	return EventNameOrderCancellationAccepted
}
