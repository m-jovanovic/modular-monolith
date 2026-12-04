package commitdispatchedstock

import "github.com/google/uuid"

type Command struct {
	OrderID        uuid.UUID
	ShipmentNumber string
}
