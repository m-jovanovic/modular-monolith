package cancelorder

import "github.com/google/uuid"

type Command struct {
	OrderID    uuid.UUID
	CustomerID *uuid.UUID
	Reason     string
}
