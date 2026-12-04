package movements

import (
	"net/http"
	"strconv"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	invapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application"
)

func GetStockMovementsHandler(svc *invapp.Service) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		q := r.URL.Query()
		var productID *uuid.UUID
		if raw := strings.TrimSpace(q.Get("productId")); raw != "" {
			if parsed, err := uuid.Parse(raw); err == nil && parsed != uuid.Nil {
				productID = &parsed
			}
		}
		limit := 50
		if l, err := strconv.Atoi(q.Get("limit")); err == nil && l > 0 {
			limit = l
		}
		res, err := svc.GetStockMovements(r.Context(), productID, limit)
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
