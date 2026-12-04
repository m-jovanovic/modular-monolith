package provisionstockitem

import "github.com/google/uuid"

type Command struct {
	ProductID        uuid.UUID
	SKU              string
	ProductName      string
	InitialQuantity  int
	ReorderThreshold int
}
