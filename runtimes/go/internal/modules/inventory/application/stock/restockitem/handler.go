package restockitem

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/abstractions"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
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
	if cmd.Quantity <= 0 {
		verrs = append(verrs, domain.NewValidationFieldError("Quantity.Invalid", "Quantity must be greater than zero."))
	}
	if len(cmd.Reference) > 250 {
		verrs = append(verrs, domain.NewValidationFieldError("Reference.Invalid", "Reference must not exceed 250 characters."))
	}
	if len(verrs) > 0 {
		return domain.FailureUnit(domain.NewValidation(verrs...)), nil
	}

	var outRes domain.Result[struct{}]
	err := h.store.ExecuteInTx(ctx, func(txCtx context.Context) error {
		locked, err := h.store.GetByProductIDsForUpdate(txCtx, []uuid.UUID{cmd.ProductID})
		if err != nil {
			return err
		}
		item := locked[cmd.ProductID]
		if item == nil {
			outRes = domain.FailureUnit(invdomain.ErrStockItemNotFound(cmd.ProductID))
			return nil
		}

		mvRes := item.Restock(cmd.Quantity, cmd.Reference, h.clock.NowUTC())
		if mvRes.IsFailure() {
			outRes = domain.FailureUnit(mvRes.Error())
			return nil
		}
		mv := mvRes.Value()
		if err := h.store.SaveStockMutation(txCtx, item, &mv); err != nil {
			return err
		}
		outRes = domain.SuccessUnit()
		return nil
	})
	return outRes, err
}
