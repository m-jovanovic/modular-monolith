package features

import (
	"context"
	"net/http"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/database"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
)

type MarkShipmentPackedCommand struct {
	ShipmentID uuid.UUID
}

type MarkShipmentPackedHandler struct {
	db    *database.DB
	clock application.Clock
}

func NewMarkShipmentPackedHandler(db *database.DB, clock application.Clock) *MarkShipmentPackedHandler {
	return &MarkShipmentPackedHandler{db: db, clock: clock}
}

func (h *MarkShipmentPackedHandler) Handle(ctx context.Context, cmd MarkShipmentPackedCommand) (domain.Result[struct{}], error) {
	if cmd.ShipmentID == uuid.Nil {
		return domain.FailureUnit(domain.NewValidation(
			domain.NewValidationFieldError("ShipmentId.Invalid", "ShipmentId is required."),
		)), nil
	}
	sh, err := h.db.GetShipment(ctx, cmd.ShipmentID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if sh == nil {
		return domain.FailureUnit(shpdomain.ErrShipmentNotFound(cmd.ShipmentID)), nil
	}
	if res := sh.MarkPacked(h.clock.NowUTC()); res.IsFailure() {
		return res, nil
	}
	if err := h.db.SaveShipment(ctx, sh); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}

// MarkShipmentPackedEndpoint handles POST /api/shipments/{id}/pack.
func MarkShipmentPackedEndpoint(h *MarkShipmentPackedHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, ok := presentation.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}
		res, err := h.Handle(r.Context(), MarkShipmentPackedCommand{ShipmentID: id})
		if err != nil {
			presentation.WriteUnexpectedError(w, err)
			return
		}
		if res.IsFailure() {
			presentation.WriteProblem(w, res.Error())
			return
		}
		w.WriteHeader(http.StatusNoContent)
	}
}
