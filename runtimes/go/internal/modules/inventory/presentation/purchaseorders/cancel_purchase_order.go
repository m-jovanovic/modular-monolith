package purchaseorders

import (
	"net/http"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	invapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/purchaseorders/cancelpurchaseorder"
)

func CancelPurchaseOrderHandler(svc *invapp.Service) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, ok := presentation.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}

		result, err := svc.CancelPurchaseOrder(r.Context(), cancelpurchaseorder.Command{ID: id})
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
