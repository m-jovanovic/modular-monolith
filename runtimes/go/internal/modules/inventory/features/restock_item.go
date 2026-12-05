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

type RestockItemCommand struct {
	ProductID uuid.UUID
	Quantity  int
	Reference string
}

type RestockItemHandler struct {
	db    *database.DB
	clock application.Clock
}

func NewRestockItemHandler(db *database.DB, clock application.Clock) *RestockItemHandler {
	return &RestockItemHandler{db: db, clock: clock}
}

func (h *RestockItemHandler) Handle(ctx context.Context, cmd RestockItemCommand) (domain.Result[struct{}], error) {
	var verrs []domain.Error
	if cmd.ProductID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("ProductId.Invalid", "ProductId is required."))
	}
	if cmd.Quantity <= 0 {
		verrs = append(verrs, domain.NewValidationFieldError("Quantity.Invalid", "Quantity must be greater than zero."))
	}
	if len(cmd.Reference) > 250 {
		verrs = append(verrs, domain.NewValidationFieldError("Reference.Invalid", "Reference must not exceed 250 characters."))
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

		mvRes := item.Restock(cmd.Quantity, cmd.Reference, h.clock.NowUTC())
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

type restockRequest struct {
	Quantity  int     `json:"quantity"`
	Reference *string `json:"reference"`
}

func RestockItemEndpoint(h *RestockItemHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		productID, ok := presentation.ParsePathUUID(w, r, "productId")
		if !ok {
			return
		}
		var req restockRequest
		if verr, ok := presentation.DecodeJSON(r, &req); !ok {
			presentation.WriteProblem(w, verr)
			return
		}
		ref := ""
		if req.Reference != nil {
			ref = *req.Reference
		}
		res, err := h.Handle(r.Context(), RestockItemCommand{ProductID: productID, Quantity: req.Quantity, Reference: ref})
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
