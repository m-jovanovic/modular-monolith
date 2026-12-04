package placeorder

import "github.com/google/uuid"

type PlaceOrderLineRequest struct {
	ProductID uuid.UUID
	Quantity  int
}

type Command struct {
	CustomerID         uuid.UUID
	FallbackEmail      string
	RecipientName      string
	ShippingStreet     string
	ShippingCity       string
	ShippingCountry    string
	ShippingPostalCode string
	Items              []PlaceOrderLineRequest
}
