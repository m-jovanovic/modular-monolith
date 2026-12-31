package features

import (
	"context"
	"net/http"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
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
	clock common.Clock
}

func NewRestockItemHandler(db *database.DB, clock common.Clock) *RestockItemHandler {
	return &RestockItemHandler{db: db, clock: clock}
}

func (h *RestockItemHandler) Handle(ctx context.Context, cmd RestockItemCommand) (domain.Result[struct{}], error) {
	v := domain.NewValidator()
	v.NotEmptyUUID("ProductId", cmd.ProductID)
	v.GreaterThan("Quantity", float64(cmd.Quantity), 0)
	v.MaxLength("Reference", cmd.Reference, 250)
	if verr, failed := v.Err(); failed {
		return domain.FailureUnit(verr), nil
	}

	return h.db.ChangeStockItem(ctx, cmd.ProductID, func(item *invdomain.StockItem) domain.Result[invdomain.StockMovement] {
		return item.Restock(cmd.Quantity, cmd.Reference, h.clock.NowUTC())
	})
}

type restockRequest struct {
	Quantity  int32   `json:"quantity"`
	Reference *string `json:"reference"`
}

func RestockItemEndpoint(h *RestockItemHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		productID, ok := web.ParsePathUUID(w, r, "productId")
		if !ok {
			return
		}
		var req restockRequest
		if verr, ok := web.DecodeJSON(r, &req); !ok {
			web.WriteProblem(w, verr)
			return
		}
		res, err := h.Handle(r.Context(), RestockItemCommand{ProductID: productID, Quantity: int(req.Quantity), Reference: web.StringOr(req.Reference, "")})
		web.WriteNoContent(w, res, err)
	}
}
