package features

import (
	"context"
	"net/http"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/contracts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/database"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
)

type ConfirmShipmentDeliveryCommand struct {
	ShipmentID uuid.UUID
}

type ConfirmShipmentDeliveryHandler struct {
	db    *database.DB
	clock application.Clock
}

func NewConfirmShipmentDeliveryHandler(db *database.DB, clock application.Clock) *ConfirmShipmentDeliveryHandler {
	return &ConfirmShipmentDeliveryHandler{db: db, clock: clock}
}

func (h *ConfirmShipmentDeliveryHandler) Handle(ctx context.Context, cmd ConfirmShipmentDeliveryCommand) (domain.Result[struct{}], error) {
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
	if res := sh.ConfirmDelivery(h.clock.NowUTC()); res.IsFailure() {
		return res, nil
	}
	if err := h.db.SaveShipment(ctx, sh); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}

// ConfirmShipmentDeliveryEndpoint handles POST /api/shipments/{id}/deliver.
func ConfirmShipmentDeliveryEndpoint(h *ConfirmShipmentDeliveryHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, ok := presentation.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}
		res, err := h.Handle(r.Context(), ConfirmShipmentDeliveryCommand{ShipmentID: id})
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

// ShipmentDeliveredDomainEventHandler publishes the delivery to other modules.
type ShipmentDeliveredDomainEventHandler struct {
	eventBus application.EventBus
}

func NewShipmentDeliveredDomainEventHandler(eventBus application.EventBus) *ShipmentDeliveredDomainEventHandler {
	return &ShipmentDeliveredDomainEventHandler{eventBus: eventBus}
}

func (h *ShipmentDeliveredDomainEventHandler) Handle(ctx context.Context, evt shpdomain.ShipmentDeliveredDomainEvent) error {
	return h.eventBus.Publish(ctx, contracts.ShipmentDeliveredIntegrationEvent{
		ID:             evt.ID,
		OccurredAtUTC:  evt.OccurredAtUTC,
		ShipmentID:     evt.ShipmentID,
		ShipmentNumber: evt.ShipmentNumber,
		OrderID:        evt.OrderID,
		DeliveredAtUTC: evt.DeliveredAtUTC,
	})
}
