package getshipmentbyid

import "github.com/google/uuid"

type Query struct {
	CustomerID *uuid.UUID
	ShipmentID uuid.UUID
}
