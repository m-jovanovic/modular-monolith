package integrationevents

import (
	"time"

	"github.com/google/uuid"
)

const (
	EventNameShipmentDispatched = "ShipmentDispatchedIntegrationEvent"
	EventNameShipmentDelivered  = "ShipmentDeliveredIntegrationEvent"
)

type ShipmentDispatchedIntegrationEvent struct {
	ID             uuid.UUID `json:"id"`
	OccurredAtUTC  time.Time `json:"occurredOnUtc"`
	ShipmentID     uuid.UUID `json:"shipmentId"`
	ShipmentNumber string    `json:"shipmentNumber"`
	OrderID        uuid.UUID `json:"orderId"`
	Carrier        string    `json:"carrier"`
	TrackingCode   string    `json:"trackingCode"`
}

func (e ShipmentDispatchedIntegrationEvent) EventID() uuid.UUID       { return e.ID }
func (e ShipmentDispatchedIntegrationEvent) OccurredOnUTC() time.Time { return e.OccurredAtUTC }
func (e ShipmentDispatchedIntegrationEvent) EventTypeName() string    { return EventNameShipmentDispatched }

type ShipmentDeliveredIntegrationEvent struct {
	ID             uuid.UUID `json:"id"`
	OccurredAtUTC  time.Time `json:"occurredOnUtc"`
	ShipmentID     uuid.UUID `json:"shipmentId"`
	ShipmentNumber string    `json:"shipmentNumber"`
	OrderID        uuid.UUID `json:"orderId"`
	DeliveredAtUTC time.Time `json:"deliveredAtUtc"`
}

func (e ShipmentDeliveredIntegrationEvent) EventID() uuid.UUID       { return e.ID }
func (e ShipmentDeliveredIntegrationEvent) OccurredOnUTC() time.Time { return e.OccurredAtUTC }
func (e ShipmentDeliveredIntegrationEvent) EventTypeName() string    { return EventNameShipmentDelivered }
