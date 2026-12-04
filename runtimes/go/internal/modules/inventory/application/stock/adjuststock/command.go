package adjuststock

import "github.com/google/uuid"

type Command struct {
	ProductID        uuid.UUID
	QuantityDelta    int
	ReorderThreshold *int
	Reason           string
}
