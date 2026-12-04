package shipments

import (
	"net/http"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	shpapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application"
)

func GetShipmentsHandler(svc *shpapp.Service) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		customerID, ok := presentation.CustomerScope(w, r, "shipments:manage")
		if !ok {
			return
		}
		res, err := svc.GetShipments(r.Context(), r.URL.Query().Get("status"), customerID)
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
