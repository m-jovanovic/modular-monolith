package shipments

import (
	"net/http"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	shpapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application"
)

type dispatchRequest struct {
	Carrier      string  `json:"carrier"`
	TrackingCode *string `json:"trackingCode"`
}

func DispatchShipmentHandler(svc *shpapp.Service) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, ok := presentation.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}
		var req dispatchRequest
		if verr, ok := presentation.DecodeJSON(r, &req); !ok {
			presentation.WriteProblem(w, verr)
			return
		}
		res, err := svc.Dispatch(r.Context(), id, req.Carrier, req.TrackingCode)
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
