package provisionstockitem

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/abstractions"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
)

type Handler struct {
	store abstractions.Store
	clock application.Clock
}

func NewHandler(store abstractions.Store, clock application.Clock) *Handler {
	return &Handler{store: store, clock: clock}
}

func (h *Handler) Handle(ctx context.Context, cmd Command) error {
	existing, err := h.store.GetByProductID(ctx, cmd.ProductID)
	if err != nil {
		return err
	}
	if existing != nil {
		return nil
	}
	item, mv := invdomain.ProvisionStockItem(cmd.ProductID, cmd.SKU, cmd.ProductName, cmd.InitialQuantity, cmd.ReorderThreshold, h.clock.NowUTC())
	return h.store.InsertProvisionedStock(ctx, item, mv)
}
