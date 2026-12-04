package getcategories

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

type Reader interface {
	QueryCategories(ctx context.Context) ([]CategoryResponse, error)
}

type Handler struct {
	reader Reader
}

func NewHandler(reader Reader) *Handler {
	return &Handler{reader: reader}
}

func (h *Handler) Handle(ctx context.Context, _ Query) (domain.Result[[]CategoryResponse], error) {
	cats, err := h.reader.QueryCategories(ctx)
	if err != nil {
		return domain.Result[[]CategoryResponse]{}, err
	}
	if cats == nil {
		cats = make([]CategoryResponse, 0)
	}
	return domain.Success(cats), nil
}
