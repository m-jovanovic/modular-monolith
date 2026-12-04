package orders

import (
	"net/http"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	ordapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application"
)

func GetOrdersOverviewHandler(svc *ordapp.Service) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		customerID, ok := presentation.CustomerScope(w, r, "orders:manage")
		if !ok {
			return
		}
		res, err := svc.GetOrdersOverview(r.Context(), customerID)
		if err != nil {
			presentation.WriteUnexpectedError(w, err)
			return
		}
		if res.IsFailure() {
			presentation.WriteProblem(w, res.Error())
			return
		}
		presentation.WriteJSON(w, http.StatusOK, res.Value())
	}
}
