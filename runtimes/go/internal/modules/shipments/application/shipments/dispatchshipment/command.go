package dispatchshipment

import "github.com/google/uuid"

type Command struct {
	ShipmentID   uuid.UUID
	Carrier      string
	TrackingCode *string
}
