package getstockbyproduct

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
)

type Reader interface {
	QueryStockByProductID(ctx context.Context, productID uuid.UUID) (*StockItemResponse, error)
}

type Handler struct {
	reader Reader
}

func NewHandler(reader Reader) *Handler {
	return &Handler{reader: reader}
}

func (h *Handler) Handle(ctx context.Context, query Query) (domain.Result[StockItemResponse], error) {
	item, err := h.reader.QueryStockByProductID(ctx, query.ProductID)
	if err != nil {
		return domain.Result[StockItemResponse]{}, err
	}
	if item == nil {
		return domain.Failure[StockItemResponse](invdomain.ErrStockItemNotFound(query.ProductID)), nil
	}
	return domain.Success(*item), nil
}
