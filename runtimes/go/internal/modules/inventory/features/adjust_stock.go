package features

import (
	"context"
	"net/http"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/contracts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/database"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
)

type AdjustStockCommand struct {
	ProductID        uuid.UUID
	QuantityDelta    int
	ReorderThreshold *int
	Reason           string
}

type AdjustStockHandler struct {
	db    *database.DB
	clock application.Clock
}

func NewAdjustStockHandler(db *database.DB, clock application.Clock) *AdjustStockHandler {
	return &AdjustStockHandler{db: db, clock: clock}
}

func (h *AdjustStockHandler) Handle(ctx context.Context, cmd AdjustStockCommand) (domain.Result[struct{}], error) {
	var verrs []domain.Error
	if cmd.ProductID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("ProductId.Invalid", "ProductId is required."))
	}
	if strings.TrimSpace(cmd.Reason) == "" || len(strings.TrimSpace(cmd.Reason)) > 250 {
		verrs = append(verrs, domain.NewValidationFieldError("Reason.Invalid", "Reason is required and must not exceed 250 characters."))
	}
	if len(verrs) > 0 {
		return domain.FailureUnit(domain.NewValidation(verrs...)), nil
	}

	var outRes domain.Result[struct{}]
	err := h.db.ExecuteInTx(ctx, func(txCtx context.Context) error {
		locked, err := h.db.GetStockItemsForUpdate(txCtx, []uuid.UUID{cmd.ProductID})
		if err != nil {
			return err
		}
		item := locked[cmd.ProductID]
		if item == nil {
			outRes = domain.FailureUnit(invdomain.ErrStockItemNotFound(cmd.ProductID))
			return nil
		}

		mvRes := item.Adjust(cmd.QuantityDelta, cmd.ReorderThreshold, cmd.Reason, h.clock.NowUTC())
		if mvRes.IsFailure() {
			outRes = domain.FailureUnit(mvRes.Error())
			return nil
		}
		mv := mvRes.Value()
		if err := h.db.SaveStockMutation(txCtx, item, &mv); err != nil {
			return err
		}
		outRes = domain.SuccessUnit()
		return nil
	})
	return outRes, err
}

type LowStockDetectedDomainEventHandler struct {
	eventBus application.EventBus
}

func NewLowStockDetectedDomainEventHandler(eventBus application.EventBus) *LowStockDetectedDomainEventHandler {
	return &LowStockDetectedDomainEventHandler{eventBus: eventBus}
}

func (h *LowStockDetectedDomainEventHandler) Handle(ctx context.Context, evt invdomain.LowStockDetectedDomainEvent) error {
	return h.eventBus.Publish(ctx, contracts.LowStockDetectedIntegrationEvent{
		ID:                evt.ID,
		OccurredAtUTC:     evt.OccurredAtUTC,
		ProductID:         evt.ProductID,
		SKU:               evt.SKU,
		ProductName:       evt.ProductName,
		AvailableQuantity: evt.AvailableQuantity,
		ReorderThreshold:  evt.ReorderThreshold,
	})
}

type adjustRequest struct {
	QuantityDelta    int    `json:"quantityDelta"`
	ReorderThreshold *int   `json:"reorderThreshold"`
	Reason           string `json:"reason"`
}

func AdjustStockEndpoint(h *AdjustStockHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		productID, ok := presentation.ParsePathUUID(w, r, "productId")
		if !ok {
			return
		}
		var req adjustRequest
		if verr, ok := presentation.DecodeJSON(r, &req); !ok {
			presentation.WriteProblem(w, verr)
			return
		}
		res, err := h.Handle(r.Context(), AdjustStockCommand{ProductID: productID, QuantityDelta: req.QuantityDelta, ReorderThreshold: req.ReorderThreshold, Reason: req.Reason})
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
