package dispatchshipment

import (
	"context"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application/abstractions"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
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
	if cmd.ShipmentID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("ShipmentId.Invalid", "ShipmentId is required."))
	}
	if strings.TrimSpace(cmd.Carrier) == "" || len(strings.TrimSpace(cmd.Carrier)) > 80 {
		verrs = append(verrs, domain.NewValidationFieldError("Carrier.Invalid", "Carrier is required and must not exceed 80 characters."))
	}
	if cmd.TrackingCode != nil && len(*cmd.TrackingCode) > 80 {
		verrs = append(verrs, domain.NewValidationFieldError("TrackingCode.Invalid", "TrackingCode must not exceed 80 characters."))
	}
	if len(verrs) > 0 {
		return domain.FailureUnit(domain.NewValidation(verrs...)), nil
	}

	sh, err := h.store.GetByID(ctx, cmd.ShipmentID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if sh == nil {
		return domain.FailureUnit(shpdomain.ErrShipmentNotFound(cmd.ShipmentID)), nil
	}

	res := sh.Dispatch(cmd.Carrier, cmd.TrackingCode, h.clock.NowUTC())
	if res.IsFailure() {
		return res, nil
	}
	if err := h.store.SaveShipment(ctx, sh); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}
