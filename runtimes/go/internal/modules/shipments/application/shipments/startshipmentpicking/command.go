package startshipmentpicking

import "github.com/google/uuid"

type Command struct {
	ShipmentID uuid.UUID
}
