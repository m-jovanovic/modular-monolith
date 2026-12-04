package reserveorderstock

import "github.com/google/uuid"

type ReserveOrderStockLine struct {
	ProductID   uuid.UUID
	SKU         string
	ProductName string
	Quantity    int
}

type Command struct {
	OrderID            uuid.UUID
	OrderNumber        string
	CustomerID         *uuid.UUID
	RecipientName      string
	ShippingStreet     string
	ShippingCity       string
	ShippingCountry    string
	ShippingPostalCode string
	Lines              []ReserveOrderStockLine
}
