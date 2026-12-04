package markshipmentpacked

import "github.com/google/uuid"

type Command struct {
	ShipmentID uuid.UUID
}
