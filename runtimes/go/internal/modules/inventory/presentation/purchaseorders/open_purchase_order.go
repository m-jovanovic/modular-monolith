package purchaseorders

import (
	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	invapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/purchaseorders/openpurchaseorder"
	"net/http"
)

func OpenPurchaseOrderHandler(svc *invapp.Service) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {

		var req struct {
			ProductID uuid.UUID `json:"productId"`
			Supplier  string    `json:"supplier"`
			Quantity  int       `json:"quantity"`
		}
		if verr, ok := presentation.DecodeJSON(r, &req); !ok {
			presentation.WriteProblem(w, verr)
			return
		}
		result, err := svc.OpenPurchaseOrder(r.Context(), openpurchaseorder.Command{ProductID: req.ProductID, Supplier: req.Supplier, Quantity: req.Quantity})
		if err != nil {
			presentation.WriteUnexpectedError(w, err)
			return
		}
		if result.IsFailure() {
			presentation.WriteProblem(w, result.Error())
			return
		}
		presentation.WriteJSON(w, http.StatusCreated, map[string]uuid.UUID{"purchaseOrderId": result.Value()})
	}
}
