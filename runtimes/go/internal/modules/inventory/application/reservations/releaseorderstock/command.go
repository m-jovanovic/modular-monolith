package releaseorderstock

import "github.com/google/uuid"

type Command struct {
	OrderID     uuid.UUID
	OrderNumber string
}
