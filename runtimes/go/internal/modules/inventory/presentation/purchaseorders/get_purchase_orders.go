package purchaseorders

import (
	"net/http"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	invapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application"
)

func GetPurchaseOrdersHandler(svc *invapp.Service) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {

		result, err := svc.GetPurchaseOrders(r.Context())
		if err != nil {
			presentation.WriteUnexpectedError(w, err)
			return
		}

		presentation.WriteJSON(w, http.StatusOK, result)
	}
}
