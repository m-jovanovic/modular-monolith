package getstockmovements

type StockMovementResponse struct {
	ID            string `json:"id"`
	ProductID     string `json:"productId"`
	SKU           string `json:"sku"`
	MovementType  string `json:"movementType"`
	QuantityDelta int    `json:"quantityDelta"`
	Reference     string `json:"reference"`
	OccurredAtUTC string `json:"occurredAtUtc"`
}
