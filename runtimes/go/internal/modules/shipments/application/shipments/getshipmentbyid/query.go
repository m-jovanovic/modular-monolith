package getshipmentbyid

import "github.com/google/uuid"

type Query struct {
	ShipmentID uuid.UUID
}
