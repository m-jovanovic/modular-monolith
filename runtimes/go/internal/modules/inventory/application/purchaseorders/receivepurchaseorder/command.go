package receivepurchaseorder

import "github.com/google/uuid"

type Command struct {
	ID               uuid.UUID
	Quantity         int
	ReceiptReference string
}
