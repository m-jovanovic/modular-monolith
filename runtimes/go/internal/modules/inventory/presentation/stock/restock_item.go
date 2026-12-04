package stock

import (
	"net/http"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	invapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application"
)

type restockRequest struct {
	Quantity  int     `json:"quantity"`
	Reference *string `json:"reference"`
}

func RestockItemHandler(svc *invapp.Service) http.HandlerFunc {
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
		res, err := svc.RestockItem(r.Context(), productID, req.Quantity, ref)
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
