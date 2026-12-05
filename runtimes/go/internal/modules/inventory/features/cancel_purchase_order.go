package features

import (
	"context"
	"net/http"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/database"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
)

type CancelPurchaseOrderCommand struct {
	ID uuid.UUID
}

type CancelPurchaseOrderHandler struct {
	db    *database.DB
	clock application.Clock
}

func NewCancelPurchaseOrderHandler(db *database.DB, clock application.Clock) *CancelPurchaseOrderHandler {
	return &CancelPurchaseOrderHandler{db: db, clock: clock}
}

func (h *CancelPurchaseOrderHandler) Handle(ctx context.Context, cmd CancelPurchaseOrderCommand) (domain.Result[struct{}], error) {
	out := domain.SuccessUnit()
	err := h.db.ExecuteInTx(ctx, func(txCtx context.Context) error {
		order, err := h.db.GetPurchaseOrderForUpdate(txCtx, cmd.ID)
		if err != nil {
			return err
		}
		if order == nil {
			out = domain.FailureUnit(invdomain.ErrPurchaseOrderNotFound)
			return nil
		}
		if order.Status == invdomain.PurchaseOrderCancelled {
			return nil
		}
		out = order.Cancel(h.clock.NowUTC())
		if out.IsFailure() {
			return nil
		}
		return h.db.UpdatePurchaseOrder(txCtx, order)
	})
	return out, err
}

func CancelPurchaseOrderEndpoint(h *CancelPurchaseOrderHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, ok := presentation.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}

		result, err := h.Handle(r.Context(), CancelPurchaseOrderCommand{ID: id})
		if err != nil {
			presentation.WriteUnexpectedError(w, err)
			return
		}
		if result.IsFailure() {
			presentation.WriteProblem(w, result.Error())
			return
		}
		w.WriteHeader(http.StatusNoContent)
	}
}
