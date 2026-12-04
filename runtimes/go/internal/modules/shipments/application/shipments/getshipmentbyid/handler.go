package getshipmentbyid

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
)

type Reader interface {
	QueryShipmentByID(ctx context.Context, id uuid.UUID, customerID *uuid.UUID) (*ShipmentResponse, error)
}

type Handler struct {
	reader Reader
}

func NewHandler(reader Reader) *Handler {
	return &Handler{reader: reader}
}

func (h *Handler) Handle(ctx context.Context, query Query) (domain.Result[ShipmentResponse], error) {
	sh, err := h.reader.QueryShipmentByID(ctx, query.ShipmentID, query.CustomerID)
	if err != nil {
		return domain.Result[ShipmentResponse]{}, err
	}
	if sh == nil {
		return domain.Failure[ShipmentResponse](shpdomain.ErrShipmentNotFound(query.ShipmentID)), nil
	}
	return domain.Success(*sh), nil
}
