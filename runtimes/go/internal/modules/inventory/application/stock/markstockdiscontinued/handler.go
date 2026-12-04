package markstockdiscontinued

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/abstractions"
)

type Handler struct {
	store abstractions.Store
	clock application.Clock
}

func NewHandler(store abstractions.Store, clock application.Clock) *Handler {
	return &Handler{store: store, clock: clock}
}

func (h *Handler) Handle(ctx context.Context, cmd Command) error {
	return h.store.ExecuteInTx(ctx, func(txCtx context.Context) error {
		locked, err := h.store.GetByProductIDsForUpdate(txCtx, []uuid.UUID{cmd.ProductID})
		if err != nil {
			return err
		}
		item := locked[cmd.ProductID]
		if item == nil {
			return nil
		}
		item.MarkDiscontinued(h.clock.NowUTC())
		return h.store.SaveStockMutation(txCtx, item, nil)
	})
}
