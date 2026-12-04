package getorderbyid

import "github.com/google/uuid"

type Query struct {
	OrderID    uuid.UUID
	CustomerID *uuid.UUID
}
