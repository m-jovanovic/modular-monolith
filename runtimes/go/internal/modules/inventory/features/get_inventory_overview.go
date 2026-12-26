package features

import (
	"context"
	"net/http"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/auth"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
)

type GetInventoryOverviewQuery struct {
	IncludePurchaseOrders bool
}

// InventoryOverviewResponse has null purchase order numbers for a caller who may not read purchase orders.
type InventoryOverviewResponse struct {
	QuantityOnHand                int64  `json:"quantityOnHand"`
	QuantityReserved              int64  `json:"quantityReserved"`
	AvailableQuantity             int64  `json:"availableQuantity"`
	OutstandingPurchaseOrderCount *int   `json:"outstandingPurchaseOrderCount"`
	QuantityOnOrder               *int64 `json:"quantityOnOrder"`
}

type GetInventoryOverviewHandler struct {
	pool *pgxpool.Pool
}

func NewGetInventoryOverviewHandler(pool *pgxpool.Pool) *GetInventoryOverviewHandler {
	return &GetInventoryOverviewHandler{pool: pool}
}

func (h *GetInventoryOverviewHandler) Handle(ctx context.Context, query GetInventoryOverviewQuery) (domain.Result[InventoryOverviewResponse], error) {
	const sql = `
		SELECT s.on_hand, s.reserved, s.on_hand - s.reserved, p.outstanding, p.on_order
		FROM (
			SELECT COALESCE(SUM(quantity_on_hand), 0)::bigint AS on_hand,
			       COALESCE(SUM(quantity_reserved), 0)::bigint AS reserved
			FROM inventory.stock_items
		) s
		LEFT JOIN (
			SELECT COUNT(*)::int AS outstanding,
			       COALESCE(SUM(ordered_quantity - received_quantity), 0)::bigint AS on_order
			FROM inventory.purchase_orders
			WHERE status IN ('Open', 'PartiallyReceived')
		) p ON $1::boolean`

	var ov InventoryOverviewResponse
	if err := h.pool.QueryRow(ctx, sql, query.IncludePurchaseOrders).Scan(
		&ov.QuantityOnHand,
		&ov.QuantityReserved,
		&ov.AvailableQuantity,
		&ov.OutstandingPurchaseOrderCount,
		&ov.QuantityOnOrder,
	); err != nil {
		return domain.Result[InventoryOverviewResponse]{}, err
	}
	return domain.Success(ov), nil
}

// GetInventoryOverviewEndpoint handles GET /api/inventory/overview.
func GetInventoryOverviewEndpoint(h *GetInventoryOverviewHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		// Stock is public, purchase orders are not: the same rules as their lists.
		principal, _ := auth.PrincipalFromContext(r.Context())
		res, err := h.Handle(r.Context(), GetInventoryOverviewQuery{IncludePurchaseOrders: principal.HasPermission(PermInventoryModify)})
		if err != nil {
			web.WriteUnexpectedError(w, err)
			return
		}
		web.WriteJSON(w, http.StatusOK, res.Value())
	}
}
