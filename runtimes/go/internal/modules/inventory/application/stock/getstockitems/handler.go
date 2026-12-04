package getstockitems

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/abstractions"
)

type Handler struct {
	store abstractions.Store
}

func NewHandler(store abstractions.Store) *Handler {
	return &Handler{store: store}
}

func (h *Handler) Handle(ctx context.Context, query Query) (domain.Result[[]abstractions.StockItemResponse], error) {
	items, err := h.store.QueryStockItems(ctx, query.LowStockOnly)
	if err != nil {
		return domain.Result[[]abstractions.StockItemResponse]{}, err
	}
	if items == nil {
		items = make([]abstractions.StockItemResponse, 0)
	}
	return domain.Success(items), nil
}
