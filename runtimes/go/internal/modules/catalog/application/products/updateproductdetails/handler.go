package updateproductdetails

import (
	"context"
	"strings"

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
	if strings.TrimSpace(cmd.Name) == "" || len(strings.TrimSpace(cmd.Name)) > 200 {
		verrs = append(verrs, domain.NewValidationFieldError("Name.Invalid", "Name is required and up to 200 characters."))
	}
	if len(cmd.Description) > 2000 {
		verrs = append(verrs, domain.NewValidationFieldError("Description.Invalid", "Description must not exceed 2000 characters."))
	}
	if cmd.WeightGrams <= 0 {
		verrs = append(verrs, domain.NewValidationFieldError("WeightGrams.Invalid", "WeightGrams must be greater than zero."))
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

	res := prod.UpdateDetails(cmd.Name, cmd.Description, cmd.WeightGrams, h.clock.NowUTC())
	if res.IsFailure() {
		return res, nil
	}
	if err := h.store.SaveProduct(ctx, prod); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}
