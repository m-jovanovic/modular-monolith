package stock

import (
	"net/http"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	invapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application"
)

type adjustRequest struct {
	QuantityDelta    int    `json:"quantityDelta"`
	ReorderThreshold *int   `json:"reorderThreshold"`
	Reason           string `json:"reason"`
}

func AdjustStockHandler(svc *invapp.Service) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		productID, ok := presentation.ParsePathUUID(w, r, "productId")
		if !ok {
			return
		}
		var req adjustRequest
		if verr, ok := presentation.DecodeJSON(r, &req); !ok {
			presentation.WriteProblem(w, verr)
			return
		}
		res, err := svc.AdjustStock(r.Context(), productID, req.QuantityDelta, req.ReorderThreshold, req.Reason)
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
