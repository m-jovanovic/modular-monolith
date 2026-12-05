package features

import (
	"context"
	"net/http"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/contracts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/database"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
)

type DispatchShipmentCommand struct {
	ShipmentID   uuid.UUID
	Carrier      string
	TrackingCode *string
}

type DispatchShipmentHandler struct {
	db    *database.DB
	clock application.Clock
}

func NewDispatchShipmentHandler(db *database.DB, clock application.Clock) *DispatchShipmentHandler {
	return &DispatchShipmentHandler{db: db, clock: clock}
}

func (h *DispatchShipmentHandler) Handle(ctx context.Context, cmd DispatchShipmentCommand) (domain.Result[struct{}], error) {
	if verrs := validateDispatchShipment(cmd); len(verrs) > 0 {
		return domain.FailureUnit(domain.NewValidation(verrs...)), nil
	}
	sh, err := h.db.GetShipment(ctx, cmd.ShipmentID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if sh == nil {
		return domain.FailureUnit(shpdomain.ErrShipmentNotFound(cmd.ShipmentID)), nil
	}
	if res := sh.Dispatch(cmd.Carrier, cmd.TrackingCode, h.clock.NowUTC()); res.IsFailure() {
		return res, nil
	}
	if err := h.db.SaveShipment(ctx, sh); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}

func validateDispatchShipment(cmd DispatchShipmentCommand) []domain.Error {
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
	return verrs
}

type dispatchShipmentRequest struct {
	Carrier      string  `json:"carrier"`
	TrackingCode *string `json:"trackingCode"`
}

// DispatchShipmentEndpoint handles POST /api/shipments/{id}/dispatch.
func DispatchShipmentEndpoint(h *DispatchShipmentHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, ok := presentation.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}
		var req dispatchShipmentRequest
		if verr, ok := presentation.DecodeJSON(r, &req); !ok {
			presentation.WriteProblem(w, verr)
			return
		}
		res, err := h.Handle(r.Context(), DispatchShipmentCommand{ShipmentID: id, Carrier: req.Carrier, TrackingCode: req.TrackingCode})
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

// ShipmentDispatchedDomainEventHandler publishes the dispatch to other modules.
type ShipmentDispatchedDomainEventHandler struct {
	eventBus application.EventBus
}

func NewShipmentDispatchedDomainEventHandler(eventBus application.EventBus) *ShipmentDispatchedDomainEventHandler {
	return &ShipmentDispatchedDomainEventHandler{eventBus: eventBus}
}

func (h *ShipmentDispatchedDomainEventHandler) Handle(ctx context.Context, evt shpdomain.ShipmentDispatchedDomainEvent) error {
	return h.eventBus.Publish(ctx, contracts.ShipmentDispatchedIntegrationEvent{
		ID:             evt.ID,
		OccurredAtUTC:  evt.OccurredAtUTC,
		ShipmentID:     evt.ShipmentID,
		ShipmentNumber: evt.ShipmentNumber,
		OrderID:        evt.OrderID,
		Carrier:        evt.Carrier,
		TrackingCode:   evt.TrackingCode,
	})
}
