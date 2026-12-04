package orders

import (
	"net/http"
	"strconv"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	ordapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application"
)

func GetOrdersHandler(svc *ordapp.Service, permOrdersManage string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		principal, ok := presentation.PrincipalFromContext(r.Context())
		if !ok {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}

		q := r.URL.Query()
		mineOnly, _ := strconv.ParseBool(q.Get("mineOnly"))
		canManageAll := principal.HasPermission(permOrdersManage)

		var filterCustomerID *uuid.UUID
		if mineOnly || !canManageAll {
			cid := principal.UserID
			filterCustomerID = &cid
		}

		page := 1
		if p, err := strconv.Atoi(q.Get("page")); err == nil && p > 0 {
			page = p
		}
		pageSize := 25
		if ps, err := strconv.Atoi(q.Get("pageSize")); err == nil && ps > 0 {
			pageSize = ps
		}

		res, err := svc.GetOrders(r.Context(), filterCustomerID, q.Get("status"), page, pageSize)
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
