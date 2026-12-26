package features

import (
	"context"
	"net/http"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/database"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
)

type MarkShipmentPackedCommand struct {
	ShipmentID uuid.UUID
}

type MarkShipmentPackedHandler struct {
	db    *database.DB
	clock common.Clock
}

func NewMarkShipmentPackedHandler(db *database.DB, clock common.Clock) *MarkShipmentPackedHandler {
	return &MarkShipmentPackedHandler{db: db, clock: clock}
}

func (h *MarkShipmentPackedHandler) Handle(ctx context.Context, cmd MarkShipmentPackedCommand) (domain.Result[struct{}], error) {
	if verr, failed := domain.NewValidator().NotEmptyUUID("ShipmentId", cmd.ShipmentID).Err(); failed {
		return domain.FailureUnit(verr), nil
	}
	return h.db.ChangeShipment(ctx, cmd.ShipmentID, func(sh *shpdomain.Shipment) domain.Result[struct{}] {
		return sh.MarkPacked(h.clock.NowUTC())
	})
}

func MarkShipmentPackedEndpoint(h *MarkShipmentPackedHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, ok := web.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}
		res, err := h.Handle(r.Context(), MarkShipmentPackedCommand{ShipmentID: id})
		web.WriteNoContent(w, res, err)
	}
}
