package getproductbyid

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	catdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/domain"
)

type Reader interface {
	QueryProductByID(ctx context.Context, id uuid.UUID) (*ProductResponse, error)
}

type Handler struct {
	reader Reader
}

func NewHandler(reader Reader) *Handler {
	return &Handler{reader: reader}
}

func (h *Handler) Handle(ctx context.Context, query Query) (domain.Result[ProductResponse], error) {
	resp, err := h.reader.QueryProductByID(ctx, query.ProductID)
	if err != nil {
		return domain.Result[ProductResponse]{}, err
	}
	if resp == nil {
		return domain.Failure[ProductResponse](catdomain.ErrProductNotFound(query.ProductID)), nil
	}
	return domain.Success(*resp), nil
}
