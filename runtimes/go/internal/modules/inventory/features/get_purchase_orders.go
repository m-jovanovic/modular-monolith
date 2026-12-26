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

type PurchaseOrderResponse struct {
	ID               uuid.UUID `json:"id"`
	ProductID        uuid.UUID `json:"productId"`
	SKU              string    `json:"sku"`
	ProductName      string    `json:"productName"`
	Supplier         string    `json:"supplier"`
	OrderedQuantity  int       `json:"orderedQuantity"`
	ReceivedQuantity int       `json:"receivedQuantity"`
	Status           string    `json:"status"`
	CreatedAtUTC     time.Time `json:"createdAtUtc"`
	UpdatedAtUTC     time.Time `json:"updatedAtUtc"`
}

type GetPurchaseOrdersHandler struct {
	pool *pgxpool.Pool
}

func NewGetPurchaseOrdersHandler(pool *pgxpool.Pool) *GetPurchaseOrdersHandler {
	return &GetPurchaseOrdersHandler{pool: pool}
}

func (h *GetPurchaseOrdersHandler) Handle(ctx context.Context, status, search string, page, pageSize int) (domain.PagedList[PurchaseOrderResponse], error) {
	page, pageSize, offset := domain.NormalizePaging(page, pageSize)
	countSQL := `SELECT COUNT(*)::int FROM inventory.purchase_orders p`
	var filter common.QueryFilter
	if status = strings.TrimSpace(status); status == "Outstanding" {
		filter.Add("p.status IN ('Open', 'PartiallyReceived')")
	} else if status != "" {
		filter.AddValue("p.status = $?", status)
	}
	if term := strings.TrimSpace(search); term != "" {
		// Search both the displayed PO-<first8>-<last8> and its original prefix.
		filter.AddValue("(s.sku || ' ' || p.supplier || ' ' || s.product_name || ' PO-' || left(p.id::text, 8) || '-' || right(p.id::text, 8)) COLLATE pg_c_utf8 ILIKE $?", "%"+term+"%")
		countSQL += ` JOIN inventory.stock_items s ON s.product_id=p.product_id`
	}
	countSQL += ` ` + filter.Where()
	pageSQL := `SELECT p.id, p.product_id, s.sku, s.product_name, p.supplier, p.ordered_quantity,
        p.received_quantity, p.status, p.created_at_utc, p.updated_at_utc
        FROM inventory.purchase_orders p JOIN inventory.stock_items s ON s.product_id=p.product_id
        ` + filter.Where() + `
        ORDER BY p.created_at_utc DESC, p.id DESC
        LIMIT ` + filter.Placeholder(1) + ` OFFSET ` + filter.Placeholder(2)

	var totalCount int
	items := make([]PurchaseOrderResponse, 0)

	// The count and the page go in one batch: one pooled connection and one round trip.
	batch := &pgx.Batch{}
	batch.Queue(countSQL, filter.Args()...).QueryRow(func(row pgx.Row) error {
		return row.Scan(&totalCount)
	})
	batch.Queue(pageSQL, filter.Args(pageSize, offset)...).Query(func(rows pgx.Rows) error {
		for rows.Next() {
			var order PurchaseOrderResponse
			err := rows.Scan(&order.ID, &order.ProductID, &order.SKU, &order.ProductName, &order.Supplier, &order.OrderedQuantity, &order.ReceivedQuantity, &order.Status, &order.CreatedAtUTC, &order.UpdatedAtUTC)
			if err != nil {
				return err
			}
			order.CreatedAtUTC, order.UpdatedAtUTC = order.CreatedAtUTC.UTC(), order.UpdatedAtUTC.UTC()
			items = append(items, order)
		}
		return nil
	})
	if err := h.pool.SendBatch(ctx, batch).Close(); err != nil {
		return domain.PagedList[PurchaseOrderResponse]{}, err
	}
	return domain.NewPagedList(items, page, pageSize, totalCount), nil
}

func GetPurchaseOrdersEndpoint(h *GetPurchaseOrdersHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		q := r.URL.Query()
		page, pageSize, ok := web.PagingFromQuery(w, q)
		if !ok {
			return
		}
		result, err := h.Handle(r.Context(), q.Get("status"), q.Get("search"), page, pageSize)
		if err != nil {
			web.WriteUnexpectedError(w, err)
			return
		}

		web.WriteJSON(w, http.StatusOK, result)
	}
}
