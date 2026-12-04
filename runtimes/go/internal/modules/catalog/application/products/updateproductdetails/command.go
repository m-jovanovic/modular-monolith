package updateproductdetails

import "github.com/google/uuid"

type Command struct {
	ProductID   uuid.UUID
	Name        string
	Description string
	WeightGrams int
}
