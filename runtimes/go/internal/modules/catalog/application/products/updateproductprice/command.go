package updateproductprice

import "github.com/google/uuid"

type Command struct {
	ProductID uuid.UUID
	UnitPrice float64
}
