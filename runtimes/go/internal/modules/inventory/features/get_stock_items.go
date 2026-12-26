package features

import (
	"context"
	"net/http"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
)

type GetStockItemsQuery struct {
	LowStockOnly  bool
	Status        string
	Search        string
	LowStockFirst bool
	Page          int
	PageSize      int
}

type GetStockItemsHandler struct {
	pool *pgxpool.Pool
}

func NewGetStockItemsHandler(pool *pgxpool.Pool) *GetStockItemsHandler {
	return &GetStockItemsHandler{pool: pool}
}

// Each item has one status. "Low stock" elsewhere (lowStockOnly, isLowStock) also covers what is out of stock.
const stockStatusSQL = `(CASE WHEN s.is_discontinued THEN 'Discontinued'
		      WHEN s.quantity_on_hand = s.quantity_reserved THEN 'OutOfStock'
		      WHEN s.quantity_on_hand - s.quantity_reserved <= s.reorder_threshold THEN 'LowStock'
		      ELSE 'InStock' END)`

func (h *GetStockItemsHandler) Handle(ctx context.Context, query GetStockItemsQuery) (domain.Result[domain.PagedList[StockItemResponse]], error) {
	page, pageSize, offset := domain.NormalizePaging(query.Page, query.PageSize)
	var filter common.QueryFilter
	if query.LowStockOnly {
		filter.Add("(s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued")
	}
	if status := strings.TrimSpace(query.Status); status != "" {
		filter.AddValue(stockStatusSQL+" = $?", status)
	}
	if term := strings.TrimSpace(query.Search); term != "" {
		filter.AddValue("(s.sku || ' ' || s.product_name) COLLATE pg_c_utf8 ILIKE $?", "%"+term+"%")
	}
	orderBy := "s.sku ASC"
	if query.LowStockFirst {
		orderBy = "((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued) DESC, s.product_name ASC, s.sku ASC"
	}
	countSQL := `
		SELECT COUNT(*)::int FROM inventory.stock_items s
		` + filter.Where()
	pageSQL := `
		SELECT s.id, s.product_id, s.sku, s.product_name, s.quantity_on_hand, s.quantity_reserved,
		       (s.quantity_on_hand - s.quantity_reserved), s.reorder_threshold,
		       ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued),
		       s.is_discontinued, s.updated_at_utc
		FROM inventory.stock_items s
		` + filter.Where() + `
		ORDER BY ` + orderBy + `
		LIMIT ` + filter.Placeholder(1) + ` OFFSET ` + filter.Placeholder(2)

	var totalCount int
	items := make([]StockItemResponse, 0)

	// The count and the page go in one batch: one pooled connection and one round trip.
	batch := &pgx.Batch{}
	batch.Queue(countSQL, filter.Args()...).QueryRow(func(row pgx.Row) error {
		return row.Scan(&totalCount)
	})
	batch.Queue(pageSQL, filter.Args(pageSize, offset)...).Query(func(rows pgx.Rows) error {
		for rows.Next() {
			var id, pid uuid.UUID
			var r StockItemResponse
			var updatedAt time.Time
			if err := rows.Scan(
				&id, &pid, &r.SKU, &r.ProductName, &r.QuantityOnHand, &r.QuantityReserved,
				&r.AvailableQuantity, &r.ReorderThreshold, &r.IsLowStock, &r.IsDiscontinued, &updatedAt,
			); err != nil {
				return err
			}
			r.ID = id.String()
			r.ProductID = pid.String()
			r.UpdatedAtUTC = domain.FormatUTC(updatedAt)
			items = append(items, r)
		}
		return nil
	})
	if err := h.pool.SendBatch(ctx, batch).Close(); err != nil {
		return domain.Result[domain.PagedList[StockItemResponse]]{}, err
	}
	return domain.Success(domain.NewPagedList(items, page, pageSize, totalCount)), nil
}

func GetStockItemsEndpoint(h *GetStockItemsHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		q := r.URL.Query()
		lowStockOnly, ok := web.FlagFromQuery(w, q, "lowStockOnly")
		if !ok {
			return
		}
		lowStockFirst, ok := web.FlagFromQuery(w, q, "lowStockFirst")
		if !ok {
			return
		}
		page, pageSize, ok := web.PagingFromQuery(w, q)
		if !ok {
			return
		}
		res, err := h.Handle(r.Context(), GetStockItemsQuery{
			LowStockOnly: lowStockOnly, Status: q.Get("status"), Search: q.Get("search"), LowStockFirst: lowStockFirst, Page: page, PageSize: pageSize,
		})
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
