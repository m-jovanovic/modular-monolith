package orders

import (
	"net/http"
	"strings"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	ordapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application"
)

type cancelOrderRequest struct {
	Reason *string `json:"reason"`
}

func CancelOrderHandler(svc *ordapp.Service) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, ok := presentation.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}
		var req cancelOrderRequest
		if verr, ok := presentation.DecodeOptionalJSON(r, &req); !ok {
			presentation.WriteProblem(w, verr)
			return
		}
		reason := "Cancelled via API"
		if req.Reason != nil && strings.TrimSpace(*req.Reason) != "" {
			reason = *req.Reason
		}

		customerID, ok := presentation.CustomerScope(w, r, "orders:manage")
		if !ok {
			return
		}
		res, err := svc.CancelOrder(r.Context(), id, reason, customerID)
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
