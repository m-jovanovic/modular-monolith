package restockitem

import "github.com/google/uuid"

type Command struct {
	ProductID uuid.UUID
	Quantity  int
	Reference string
}
