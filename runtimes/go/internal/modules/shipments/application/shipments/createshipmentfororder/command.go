package createshipmentfororder

import (
	"github.com/google/uuid"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
)

type Command struct {
	OrderID            uuid.UUID
	OrderNumber        string
	CustomerID         *uuid.UUID
	RecipientName      string
	ShippingStreet     string
	ShippingCity       string
	ShippingCountry    string
	ShippingPostalCode string
	Items              []shpdomain.ShipmentItemInput
}
