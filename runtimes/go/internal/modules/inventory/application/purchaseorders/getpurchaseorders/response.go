package getpurchaseorders

import (
	"github.com/google/uuid"
	"time"
)

type Response struct {
	ID               uuid.UUID `json:"id"`
	ProductID        uuid.UUID `json:"productId"`
	SKU              string    `json:"sku"`
	ProductName      string    `json:"productName"`
	Supplier         string    `json:"supplier"`
	OrderedQuantity  int       `json:"orderedQuantity"`
	ReceivedQuantity int       `json:"receivedQuantity"`
	Status           string    `json:"status"`
	CreatedAtUTC     time.Time `json:"createdAtUtc"`
	UpdatedAtUTC     time.Time `json:"updatedAtUtc"`
}
