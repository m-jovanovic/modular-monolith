package createproduct

import "github.com/google/uuid"

type Command struct {
	CategoryID           uuid.UUID
	SKU                  string
	Name                 string
	Description          string
	UnitPrice            float64
	Currency             string
	WeightGrams          int
	InitialStockQuantity int
	ReorderThreshold     int
	PublishImmediately   bool
}
