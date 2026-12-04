package cancelorder

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application/abstractions"
	orddomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/domain"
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
	if cmd.OrderID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("OrderId.Invalid", "OrderId is required."))
	}
	if len(cmd.Reason) > 500 {
		verrs = append(verrs, domain.NewValidationFieldError("Reason.Invalid", "Reason must not exceed 500 characters."))
	}
	if len(verrs) > 0 {
		return domain.FailureUnit(domain.NewValidation(verrs...)), nil
	}

	order, err := h.store.GetOrderByID(ctx, cmd.OrderID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if order == nil || (cmd.CustomerID != nil && order.CustomerID != *cmd.CustomerID) {
		return domain.FailureUnit(orddomain.ErrOrderNotFound(cmd.OrderID)), nil
	}

	res := order.Cancel(cmd.Reason, h.clock.NowUTC())
	if res.IsFailure() {
		return res, nil
	}
	if err := h.store.SaveOrder(ctx, order); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}
