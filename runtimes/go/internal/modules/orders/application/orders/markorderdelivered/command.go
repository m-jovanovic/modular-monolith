package markorderdelivered

import "github.com/google/uuid"

type Command struct {
	OrderID uuid.UUID
}
