package getordersoverview

import "github.com/google/uuid"

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

type Reader interface {
	QueryOrdersOverview(ctx context.Context, customerID *uuid.UUID) (OrdersOverviewResponse, error)
}

type Handler struct {
	reader Reader
}

func NewHandler(reader Reader) *Handler {
	return &Handler{reader: reader}
}

func (h *Handler) Handle(ctx context.Context, query Query) (domain.Result[OrdersOverviewResponse], error) {
	ov, err := h.reader.QueryOrdersOverview(ctx, query.CustomerID)
	if err != nil {
		return domain.Result[OrdersOverviewResponse]{}, err
	}
	return domain.Success(ov), nil
}
