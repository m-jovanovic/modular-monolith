package features

import (
	"context"
	"net/http"
	"strconv"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
)

type GetStockItemsQuery struct {
	LowStockOnly bool
}

type GetStockItemsHandler struct {
	pool *pgxpool.Pool
}

func NewGetStockItemsHandler(pool *pgxpool.Pool) *GetStockItemsHandler {
	return &GetStockItemsHandler{pool: pool}
}

func (h *GetStockItemsHandler) Handle(ctx context.Context, query GetStockItemsQuery) (domain.Result[[]StockItemResponse], error) {
	items, err := queryStockItems(ctx, h.pool, query.LowStockOnly)
	if err != nil {
		return domain.Result[[]StockItemResponse]{}, err
	}
	if items == nil {
		items = make([]StockItemResponse, 0)
	}
	return domain.Success(items), nil
}

func GetStockItemsEndpoint(h *GetStockItemsHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		lowStockOnly, _ := strconv.ParseBool(r.URL.Query().Get("lowStockOnly"))
		res, err := h.Handle(r.Context(), GetStockItemsQuery{LowStockOnly: lowStockOnly})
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

func queryStockItems(ctx context.Context, pool *pgxpool.Pool, lowStockOnly bool) ([]StockItemResponse, error) {
	const sql = `
		SELECT s.id, s.product_id, s.sku, s.product_name, s.quantity_on_hand, s.quantity_reserved,
		       (s.quantity_on_hand - s.quantity_reserved), s.reorder_threshold,
		       ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued),
		       s.is_discontinued, s.updated_at_utc
		FROM inventory.stock_items s
		WHERE (NOT $1 OR ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued))
		ORDER BY s.sku ASC`

	rows, err := pool.Query(ctx, sql, lowStockOnly)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	items := make([]StockItemResponse, 0)
	for rows.Next() {
		var id, pid uuid.UUID
		var r StockItemResponse
		var updatedAt time.Time
		if err := rows.Scan(
			&id, &pid, &r.SKU, &r.ProductName, &r.QuantityOnHand, &r.QuantityReserved,
			&r.AvailableQuantity, &r.ReorderThreshold, &r.IsLowStock, &r.IsDiscontinued, &updatedAt,
		); err != nil {
			return nil, err
		}
		r.ID = id.String()
		r.ProductID = pid.String()
		r.UpdatedAtUTC = domain.FormatUTC(updatedAt)
		items = append(items, r)
	}
	return items, rows.Err()
}
