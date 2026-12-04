package getshipments

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application/abstractions"
)

type Handler struct {
	store abstractions.Store
}

func NewHandler(store abstractions.Store) *Handler {
	return &Handler{store: store}
}

func (h *Handler) Handle(ctx context.Context, query Query) (domain.Result[[]abstractions.ShipmentResponse], error) {
	list, err := h.store.QueryShipments(ctx, query.Status, query.CustomerID)
	if err != nil {
		return domain.Result[[]abstractions.ShipmentResponse]{}, err
	}
	if list == nil {
		list = make([]abstractions.ShipmentResponse, 0)
	}
	return domain.Success(list), nil
}
