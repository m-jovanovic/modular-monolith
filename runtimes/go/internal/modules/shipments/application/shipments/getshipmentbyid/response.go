package getshipmentbyid

type ShipmentItemResponse struct {
	ID          string `json:"id"`
	ProductID   string `json:"productId"`
	SKU         string `json:"sku"`
	ProductName string `json:"productName"`
	Quantity    int    `json:"quantity"`
}

type ShipmentResponse struct {
	ID                 string                 `json:"id"`
	ShipmentNumber     string                 `json:"shipmentNumber"`
	OrderID            string                 `json:"orderId"`
	OrderNumber        string                 `json:"orderNumber"`
	RecipientName      string                 `json:"recipientName"`
	ShippingStreet     string                 `json:"shippingStreet"`
	ShippingCity       string                 `json:"shippingCity"`
	ShippingCountry    string                 `json:"shippingCountry"`
	ShippingPostalCode string                 `json:"shippingPostalCode"`
	Status             string                 `json:"status"`
	Carrier            *string                `json:"carrier"`
	TrackingCode       *string                `json:"trackingCode"`
	CreatedAtUTC       string                 `json:"createdAtUtc"`
	DispatchedAtUTC    *string                `json:"dispatchedAtUtc"`
	DeliveredAtUTC     *string                `json:"deliveredAtUtc"`
	Items              []ShipmentItemResponse `json:"items"`
}
