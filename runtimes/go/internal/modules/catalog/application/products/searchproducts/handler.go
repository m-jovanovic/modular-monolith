package searchproducts

import (
	"context"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application/abstractions"
)

type Handler struct {
	store abstractions.Store
}

func NewHandler(store abstractions.Store) *Handler {
	return &Handler{store: store}
}

func (h *Handler) Handle(ctx context.Context, query Query) (domain.Result[application.PagedList[abstractions.ProductResponse]], error) {
	page := query.Page
	if page < 1 {
		page = 1
	}
	pageSize := query.PageSize
	if pageSize < 1 {
		pageSize = 1
	}
	if pageSize > 100 {
		pageSize = 100
	}
	paged, err := h.store.SearchProducts(ctx, query.Search, query.CategoryID, query.Status, page, pageSize)
	if err != nil {
		return domain.Result[application.PagedList[abstractions.ProductResponse]]{}, err
	}
	return domain.Success(paged), nil
}
