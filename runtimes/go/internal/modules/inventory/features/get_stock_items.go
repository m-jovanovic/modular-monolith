package features

import (
	"context"
	"net/http"
	"strconv"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
)

type GetStockItemsQuery struct {
	LowStockOnly bool
	Page         int
	PageSize     int
}

type GetStockItemsHandler struct {
	pool *pgxpool.Pool
}

func NewGetStockItemsHandler(pool *pgxpool.Pool) *GetStockItemsHandler {
	return &GetStockItemsHandler{pool: pool}
}

func (h *GetStockItemsHandler) Handle(ctx context.Context, query GetStockItemsQuery) (domain.Result[domain.PagedList[StockItemResponse]], error) {
	page, pageSize, offset := domain.NormalizePaging(query.Page, query.PageSize)
	const countSQL = `
		SELECT COUNT(*)::int FROM inventory.stock_items s
		WHERE (NOT $1 OR ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued))`
	var totalCount int
	if err := h.pool.QueryRow(ctx, countSQL, query.LowStockOnly).Scan(&totalCount); err != nil {
		return domain.Result[domain.PagedList[StockItemResponse]]{}, err
	}
	items, err := queryStockItems(ctx, h.pool, query.LowStockOnly, pageSize, offset)
	if err != nil {
		return domain.Result[domain.PagedList[StockItemResponse]]{}, err
	}
	return domain.Success(domain.NewPagedList(items, page, pageSize, totalCount)), nil
}

func GetStockItemsEndpoint(h *GetStockItemsHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		lowStockOnly, _ := strconv.ParseBool(r.URL.Query().Get("lowStockOnly"))
		page, pageSize := web.PagingFromQuery(r)
		res, err := h.Handle(r.Context(), GetStockItemsQuery{LowStockOnly: lowStockOnly, Page: page, PageSize: pageSize})
		if err != nil {
			web.WriteUnexpectedError(w, err)
			return
		}
		if res.IsFailure() {
			web.WriteProblem(w, res.Error())
			return
		}
		web.WriteJSON(w, http.StatusOK, res.Value())
	}
}

func queryStockItems(ctx context.Context, pool *pgxpool.Pool, lowStockOnly bool, limit, offset int) ([]StockItemResponse, error) {
	const sql = `
		SELECT s.id, s.product_id, s.sku, s.product_name, s.quantity_on_hand, s.quantity_reserved,
		       (s.quantity_on_hand - s.quantity_reserved), s.reorder_threshold,
		       ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued),
		       s.is_discontinued, s.updated_at_utc
		FROM inventory.stock_items s
		WHERE (NOT $1 OR ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued))
		ORDER BY s.sku ASC
		LIMIT $2 OFFSET $3`

	rows, err := pool.Query(ctx, sql, lowStockOnly, limit, offset)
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
