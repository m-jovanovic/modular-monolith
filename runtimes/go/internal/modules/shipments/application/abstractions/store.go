package abstractions

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application/shipments/getshipmentbyid"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
)

type (
	ShipmentItemResponse = getshipmentbyid.ShipmentItemResponse
	ShipmentResponse     = getshipmentbyid.ShipmentResponse
)

type Store interface {
	GetByID(ctx context.Context, id uuid.UUID) (*shpdomain.Shipment, error)
	GetByOrderID(ctx context.Context, orderID uuid.UUID) (*shpdomain.Shipment, error)
	InsertShipment(ctx context.Context, s *shpdomain.Shipment) error
	SaveShipment(ctx context.Context, s *shpdomain.Shipment) error

	QueryShipments(ctx context.Context, status string, customerID *uuid.UUID) ([]ShipmentResponse, error)
	QueryShipmentByID(ctx context.Context, id uuid.UUID, customerID *uuid.UUID) (*ShipmentResponse, error)
}
