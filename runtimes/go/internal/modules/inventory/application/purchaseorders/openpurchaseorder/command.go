package openpurchaseorder

import "github.com/google/uuid"

type Command struct {
	ProductID uuid.UUID
	Supplier  string
	Quantity  int
}
