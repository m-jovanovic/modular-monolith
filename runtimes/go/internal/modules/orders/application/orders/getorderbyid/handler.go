package getorderbyid

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	orddomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/domain"
)

type Reader interface {
	QueryOrderByID(ctx context.Context, id uuid.UUID) (*OrderResponse, error)
}

type Handler struct {
	reader Reader
}

func NewHandler(reader Reader) *Handler {
	return &Handler{reader: reader}
}

func (h *Handler) Handle(ctx context.Context, query Query) (domain.Result[OrderResponse], error) {
	resp, err := h.reader.QueryOrderByID(ctx, query.OrderID)
	if err != nil {
		return domain.Result[OrderResponse]{}, err
	}
	if resp == nil || (query.CustomerID != nil && resp.CustomerID != query.CustomerID.String()) {
		return domain.Failure[OrderResponse](orddomain.ErrOrderNotFound(query.OrderID)), nil
	}
	return domain.Success(*resp), nil
}
