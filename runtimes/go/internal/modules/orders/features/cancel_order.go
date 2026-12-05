package features

import (
	"context"
	"net/http"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/contracts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/database"
	orddomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/domain"
)

type CancelOrderCommand struct {
	OrderID    uuid.UUID
	CustomerID *uuid.UUID
	Reason     string
}

type CancelOrderHandler struct {
	db    *database.DB
	clock application.Clock
}

func NewCancelOrderHandler(db *database.DB, clock application.Clock) *CancelOrderHandler {
	return &CancelOrderHandler{db: db, clock: clock}
}

func (h *CancelOrderHandler) Handle(ctx context.Context, cmd CancelOrderCommand) (domain.Result[struct{}], error) {
	if verrs := validateCancelOrder(cmd); len(verrs) > 0 {
		return domain.FailureUnit(domain.NewValidation(verrs...)), nil
	}
	order, err := h.db.GetOrder(ctx, cmd.OrderID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if order == nil || (cmd.CustomerID != nil && order.CustomerID != *cmd.CustomerID) {
		return domain.FailureUnit(orddomain.ErrOrderNotFound(cmd.OrderID)), nil
	}
	if res := order.Cancel(cmd.Reason, h.clock.NowUTC()); res.IsFailure() {
		return res, nil
	}
	if err := h.db.SaveOrder(ctx, order); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}

func validateCancelOrder(cmd CancelOrderCommand) []domain.Error {
	var verrs []domain.Error
	if cmd.OrderID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("OrderId.Invalid", "OrderId is required."))
	}
	if len(cmd.Reason) > 500 {
		verrs = append(verrs, domain.NewValidationFieldError("Reason.Invalid", "Reason must not exceed 500 characters."))
	}
	return verrs
}

type cancelOrderRequest struct {
	Reason *string `json:"reason"`
}

// CancelOrderEndpoint handles POST /api/orders/{id}/cancel.
func CancelOrderEndpoint(h *CancelOrderHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, ok := presentation.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}
		var req cancelOrderRequest
		if verr, ok := presentation.DecodeOptionalJSON(r, &req); !ok {
			presentation.WriteProblem(w, verr)
			return
		}
		reason := "Cancelled via API"
		if req.Reason != nil && strings.TrimSpace(*req.Reason) != "" {
			reason = *req.Reason
		}
		customerID, ok := presentation.CustomerScope(w, r, PermOrdersManage)
		if !ok {
			return
		}
		res, err := h.Handle(r.Context(), CancelOrderCommand{OrderID: id, Reason: reason, CustomerID: customerID})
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

// OrderCancelledDomainEventHandler publishes the cancellation to other modules.
type OrderCancelledDomainEventHandler struct {
	eventBus application.EventBus
}

func NewOrderCancelledDomainEventHandler(eventBus application.EventBus) *OrderCancelledDomainEventHandler {
	return &OrderCancelledDomainEventHandler{eventBus: eventBus}
}

func (h *OrderCancelledDomainEventHandler) Handle(ctx context.Context, evt orddomain.OrderCancelledDomainEvent) error {
	return h.eventBus.Publish(ctx, contracts.OrderCancelledIntegrationEvent{
		ID:            evt.ID,
		OccurredAtUTC: evt.OccurredAtUTC,
		OrderID:       evt.OrderID,
		OrderNumber:   evt.OrderNumber,
		Reason:        evt.Reason,
	})
}
