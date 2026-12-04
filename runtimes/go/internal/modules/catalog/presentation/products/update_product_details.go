package products

import (
	"net/http"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	catapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application"
)

type updateProductDetailsRequest struct {
	Name        string  `json:"name"`
	Description *string `json:"description"`
	WeightGrams int     `json:"weightGrams"`
}

func UpdateProductDetailsHandler(svc *catapp.Service) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, ok := presentation.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}
		var req updateProductDetailsRequest
		if verr, ok := presentation.DecodeJSON(r, &req); !ok {
			presentation.WriteProblem(w, verr)
			return
		}
		desc := ""
		if req.Description != nil {
			desc = *req.Description
		}
		res, err := svc.UpdateProductDetails(r.Context(), catapp.UpdateProductDetailsCommand{
			ProductID:   id,
			Name:        req.Name,
			Description: desc,
			WeightGrams: req.WeightGrams,
		})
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
