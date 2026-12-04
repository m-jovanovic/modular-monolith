package updateproductprice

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
	var verrs []domain.Error
	if cmd.ProductID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("ProductId.Invalid", "ProductId is required."))
	}
	if cmd.UnitPrice <= 0 {
		verrs = append(verrs, domain.NewValidationFieldError("UnitPrice.Invalid", "Unit price must be greater than zero."))
	}
	if len(verrs) > 0 {
		return domain.FailureUnit(domain.NewValidation(verrs...)), nil
	}

	prod, err := h.store.GetProductByID(ctx, cmd.ProductID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if prod == nil {
		return domain.FailureUnit(catdomain.ErrProductNotFound(cmd.ProductID)), nil
	}

	res := prod.UpdatePrice(cmd.UnitPrice, h.clock.NowUTC())
	if res.IsFailure() {
		return res, nil
	}
	if err := h.store.SaveProduct(ctx, prod); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}
