package cancelshipmentbyorder

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application/abstractions"
)

type Handler struct {
	store abstractions.Store
	clock application.Clock
}

func NewHandler(store abstractions.Store, clock application.Clock) *Handler {
	return &Handler{store: store, clock: clock}
}

func (h *Handler) Handle(ctx context.Context, cmd Command) error {
	sh, err := h.store.GetByOrderID(ctx, cmd.OrderID)
	if err != nil || sh == nil {
		return err
	}
	res := sh.CancelBeforeDispatch(h.clock.NowUTC())
	if res.IsFailure() {
		// Already Dispatched/Delivered -> preserve warehouse integrity as no-op.
		return nil
	}
	return h.store.SaveShipment(ctx, sh)
}
