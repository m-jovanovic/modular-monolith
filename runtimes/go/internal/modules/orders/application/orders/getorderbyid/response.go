package getorderbyid

type OrderItemResponse struct {
	ID          string  `json:"id"`
	ProductID   string  `json:"productId"`
	SKU         string  `json:"sku"`
	ProductName string  `json:"productName"`
	Quantity    int     `json:"quantity"`
	UnitPrice   float64 `json:"unitPrice"`
	LineTotal   float64 `json:"lineTotal"`
}

type OrderResponse struct {
	ID                 string              `json:"id"`
	OrderNumber        string              `json:"orderNumber"`
	CustomerID         string              `json:"customerId"`
	CustomerName       string              `json:"customerName"`
	CustomerEmail      string              `json:"customerEmail"`
	ShippingStreet     string              `json:"shippingStreet"`
	ShippingCity       string              `json:"shippingCity"`
	ShippingCountry    string              `json:"shippingCountry"`
	ShippingPostalCode string              `json:"shippingPostalCode"`
	Currency           string              `json:"currency"`
	TotalAmount        float64             `json:"totalAmount"`
	Status             string              `json:"status"`
	Carrier            *string             `json:"carrier"`
	TrackingCode       *string             `json:"trackingCode"`
	RejectionReason    *string             `json:"rejectionReason"`
	CancellationReason *string             `json:"cancellationReason"`
	CreatedAtUTC       string              `json:"createdAtUtc"`
	UpdatedAtUTC       string              `json:"updatedAtUtc"`
	Items              []OrderItemResponse `json:"items"`
}
