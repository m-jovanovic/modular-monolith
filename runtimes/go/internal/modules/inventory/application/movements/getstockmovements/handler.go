package getstockmovements

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

type Reader interface {
	QueryStockMovements(ctx context.Context, productID *uuid.UUID, limit int) ([]StockMovementResponse, error)
}

type Handler struct {
	reader Reader
}

func NewHandler(reader Reader) *Handler {
	return &Handler{reader: reader}
}

func (h *Handler) Handle(ctx context.Context, query Query) (domain.Result[[]StockMovementResponse], error) {
	limit := query.Limit
	if limit < 1 {
		limit = 1
	}
	if limit > 200 {
		limit = 200
	}
	items, err := h.reader.QueryStockMovements(ctx, query.ProductID, limit)
	if err != nil {
		return domain.Result[[]StockMovementResponse]{}, err
	}
	if items == nil {
		items = make([]StockMovementResponse, 0)
	}
	return domain.Success(items), nil
}
