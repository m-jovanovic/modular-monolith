package getstockbyproduct

type StockItemResponse struct {
	ID                string `json:"id"`
	ProductID         string `json:"productId"`
	SKU               string `json:"sku"`
	ProductName       string `json:"productName"`
	QuantityOnHand    int    `json:"quantityOnHand"`
	QuantityReserved  int    `json:"quantityReserved"`
	AvailableQuantity int    `json:"availableQuantity"`
	ReorderThreshold  int    `json:"reorderThreshold"`
	IsLowStock        bool   `json:"isLowStock"`
	IsDiscontinued    bool   `json:"isDiscontinued"`
	UpdatedAtUTC      string `json:"updatedAtUtc"`
}
