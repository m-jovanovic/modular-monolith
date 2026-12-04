package products

import (
	"net/http"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	catapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application"
)

type updateProductPriceRequest struct {
	UnitPrice float64 `json:"unitPrice"`
}

func UpdateProductPriceHandler(svc *catapp.Service) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, ok := presentation.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}
		var req updateProductPriceRequest
		if verr, ok := presentation.DecodeJSON(r, &req); !ok {
			presentation.WriteProblem(w, verr)
			return
		}
		res, err := svc.UpdateProductPrice(r.Context(), id, req.UnitPrice)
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
