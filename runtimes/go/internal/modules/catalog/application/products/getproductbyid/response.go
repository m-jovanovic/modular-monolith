package getproductbyid

type ProductResponse struct {
	ID                   string  `json:"id"`
	CategoryID           string  `json:"categoryId"`
	CategoryName         string  `json:"categoryName"`
	SKU                  string  `json:"sku"`
	Name                 string  `json:"name"`
	Description          string  `json:"description"`
	UnitPrice            float64 `json:"unitPrice"`
	Currency             string  `json:"currency"`
	WeightGrams          int     `json:"weightGrams"`
	InitialStockQuantity int     `json:"initialStockQuantity"`
	ReorderThreshold     int     `json:"reorderThreshold"`
	Status               string  `json:"status"`
	CreatedAtUTC         string  `json:"createdAtUtc"`
	UpdatedAtUTC         string  `json:"updatedAtUtc"`
}
