package markordershipped

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application/abstractions"
)

type Handler struct {
	store abstractions.Store
	clock application.Clock
}

func NewHandler(store abstractions.Store, clock application.Clock) *Handler {
	return &Handler{store: store, clock: clock}
}

func (h *Handler) Handle(ctx context.Context, cmd Command) error {
	order, err := h.store.GetOrderByID(ctx, cmd.OrderID)
	if err != nil || order == nil {
		return err
	}
	order.MarkShipped(cmd.Carrier, cmd.TrackingCode, h.clock.NowUTC())
	return h.store.SaveOrder(ctx, order)
}
