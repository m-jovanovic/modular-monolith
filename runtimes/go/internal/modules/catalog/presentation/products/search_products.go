package products

import (
	"net/http"
	"strconv"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	catapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application"
)

func SearchProductsHandler(svc *catapp.Service) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		q := r.URL.Query()
		search := q.Get("search")
		status := q.Get("status")

		var categoryID *uuid.UUID
		if rawCat := strings.TrimSpace(q.Get("categoryId")); rawCat != "" {
			parsed, err := uuid.Parse(rawCat)
			if err == nil && parsed != uuid.Nil {
				categoryID = &parsed
			}
		}

		page := 1
		if p, err := strconv.Atoi(q.Get("page")); err == nil && p > 0 {
			page = p
		}
		pageSize := 25
		if ps, err := strconv.Atoi(q.Get("pageSize")); err == nil && ps > 0 {
			pageSize = ps
		}

		res, err := svc.SearchProducts(r.Context(), search, categoryID, status, page, pageSize)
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
