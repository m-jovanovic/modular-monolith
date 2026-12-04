package purchaseorders

import (
	"net/http"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	invapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/purchaseorders/receivepurchaseorder"
)

func ReceivePurchaseOrderHandler(svc *invapp.Service) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, ok := presentation.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}
		var req struct {
			Quantity         int    `json:"quantity"`
			ReceiptReference string `json:"receiptReference"`
		}
		if verr, ok := presentation.DecodeJSON(r, &req); !ok {
			presentation.WriteProblem(w, verr)
			return
		}
		result, err := svc.ReceivePurchaseOrder(r.Context(), receivepurchaseorder.Command{ID: id, Quantity: req.Quantity, ReceiptReference: req.ReceiptReference})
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
