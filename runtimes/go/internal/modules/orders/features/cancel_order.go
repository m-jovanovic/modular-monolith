package features

import (
	"context"
	"net/http"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/auth"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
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
	clock common.Clock
}

func NewCancelOrderHandler(db *database.DB, clock common.Clock) *CancelOrderHandler {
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
		id, ok := web.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}
		var req cancelOrderRequest
		if verr, ok := web.DecodeOptionalJSON(r, &req); !ok {
			web.WriteProblem(w, verr)
			return
		}
		reason := "Cancelled via API"
		if req.Reason != nil && strings.TrimSpace(*req.Reason) != "" {
			reason = *req.Reason
		}
		customerID, ok := auth.CustomerScope(w, r, PermOrdersManage)
		if !ok {
			return
		}
		res, err := h.Handle(r.Context(), CancelOrderCommand{OrderID: id, Reason: reason, CustomerID: customerID})
		if err != nil {
			web.WriteUnexpectedError(w, err)
			return
		}
		if res.IsFailure() {
			web.WriteProblem(w, res.Error())
			return
		}
		w.WriteHeader(http.StatusNoContent)
	}
}

// OrderCancelledDomainEventHandler publishes the cancellation to other modules.
type OrderCancelledDomainEventHandler struct {
	eventBus eventbus.Bus
}

func NewOrderCancelledDomainEventHandler(eventBus eventbus.Bus) *OrderCancelledDomainEventHandler {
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
