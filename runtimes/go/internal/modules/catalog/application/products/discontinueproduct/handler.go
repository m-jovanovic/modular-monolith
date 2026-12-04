package discontinueproduct

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application/abstractions"
	catdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/domain"
)

type Handler struct {
	store abstractions.Store
	clock application.Clock
}

func NewHandler(store abstractions.Store, clock application.Clock) *Handler {
	return &Handler{store: store, clock: clock}
}

func (h *Handler) Handle(ctx context.Context, cmd Command) (domain.Result[struct{}], error) {
	if cmd.ProductID == uuid.Nil {
		return domain.FailureUnit(domain.NewValidation(
			domain.NewValidationFieldError("ProductId.Invalid", "ProductId is required."),
		)), nil
	}
	prod, err := h.store.GetProductByID(ctx, cmd.ProductID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if prod == nil {
		return domain.FailureUnit(catdomain.ErrProductNotFound(cmd.ProductID)), nil
	}
	res := prod.Discontinue(h.clock.NowUTC())
	if res.IsFailure() {
		return res, nil
	}
	if err := h.store.SaveProduct(ctx, prod); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}
