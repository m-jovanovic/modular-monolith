package features

import (
	"context"
	"net/http"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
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
	clock common.Clock
}

func NewAdjustStockHandler(db *database.DB, clock common.Clock) *AdjustStockHandler {
	return &AdjustStockHandler{db: db, clock: clock}
}

func (h *AdjustStockHandler) Handle(ctx context.Context, cmd AdjustStockCommand) (domain.Result[struct{}], error) {
	v := domain.NewValidator()
	v.NotEmptyUUID("ProductId", cmd.ProductID)
	v.NotEmpty("Reason", cmd.Reason).MaxLength("Reason", cmd.Reason, 250)
	if verr, failed := v.Err(); failed {
		return domain.FailureUnit(verr), nil
	}

	return h.db.ChangeStockItem(ctx, cmd.ProductID, func(item *invdomain.StockItem) domain.Result[invdomain.StockMovement] {
		return item.Adjust(cmd.QuantityDelta, cmd.ReorderThreshold, cmd.Reason, h.clock.NowUTC())
	})
}

type LowStockDetectedDomainEventHandler struct {
	eventBus eventbus.Bus
}

func NewLowStockDetectedDomainEventHandler(eventBus eventbus.Bus) *LowStockDetectedDomainEventHandler {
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
	QuantityDelta    int32  `json:"quantityDelta"`
	ReorderThreshold *int32 `json:"reorderThreshold"`
	Reason           string `json:"reason"`
}

func AdjustStockEndpoint(h *AdjustStockHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		productID, ok := web.ParsePathUUID(w, r, "productId")
		if !ok {
			return
		}
		var req adjustRequest
		if verr, ok := web.DecodeJSON(r, &req); !ok {
			web.WriteProblem(w, verr)
			return
		}
		cmd := AdjustStockCommand{ProductID: productID, QuantityDelta: int(req.QuantityDelta), Reason: req.Reason}
		if req.ReorderThreshold != nil {
			threshold := int(*req.ReorderThreshold)
			cmd.ReorderThreshold = &threshold
		}
		res, err := h.Handle(r.Context(), cmd)
		web.WriteNoContent(w, res, err)
	}
}
