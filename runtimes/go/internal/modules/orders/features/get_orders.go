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
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/auth"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
)

type GetOrdersQuery struct {
	CustomerID *uuid.UUID
	Status     string
	Search     string
	Page       int
	PageSize   int
}

type GetOrdersHandler struct {
	pool *pgxpool.Pool
}

func NewGetOrdersHandler(pool *pgxpool.Pool) *GetOrdersHandler {
	return &GetOrdersHandler{pool: pool}
}

func (h *GetOrdersHandler) Handle(ctx context.Context, query GetOrdersQuery) (domain.Result[domain.PagedList[OrderResponse]], error) {
	page, pageSize, offset := domain.NormalizePaging(query.Page, query.PageSize)
	var filter common.QueryFilter
	if query.CustomerID != nil {
		filter.AddValue("o.customer_id = $?", *query.CustomerID)
	}
	if st := strings.TrimSpace(query.Status); st != "" {
		filter.AddValue("o.status = $?", st)
	}
	term := strings.TrimSpace(query.Search)
	if term != "" {
		filter.AddValue("(o.order_number || ' ' || o.customer_name || ' ' || o.customer_email) COLLATE pg_c_utf8 ILIKE $?", "%"+term+"%")
	}

	if term != "" && query.CustomerID == nil {
		done, err := common.StartTableScan(ctx)
		if err != nil {
			return domain.Result[domain.PagedList[OrderResponse]]{}, err
		}
		defer done()
	}

	// The whole read uses one pooled connection: the count and the page in one batch (one round trip),
	// then the lines of that page.
	conn, err := h.pool.Acquire(ctx)
	if err != nil {
		return domain.Result[domain.PagedList[OrderResponse]]{}, err
	}
	defer conn.Release()

	var totalCount int
	if term != "" {
		// No index serves a search, so it reads every row that the other filters leave. It does that once, for the
		// count and the page together. A page query of its own would walk the rows newest first until the page is
		// full, which is much slower than a parallel scan when few rows match.
		searchSQL := `
			SELECT t.total, ARRAY(SELECT unnest(t.ids) LIMIT ` + filter.Placeholder(1) + ` OFFSET ` + filter.Placeholder(2) + `)
			FROM (
				SELECT COUNT(*)::int AS total, array_agg(o.id ORDER BY o.created_at_utc DESC, o.id DESC) AS ids
				FROM orders.orders o
				` + filter.Where() + `
			) t`
		var found []uuid.UUID
		if err := conn.QueryRow(ctx, searchSQL, filter.Args(pageSize, offset)...).Scan(&totalCount, &found); err != nil {
			return domain.Result[domain.PagedList[OrderResponse]]{}, err
		}
		filter, offset = common.QueryFilter{}, 0
		filter.AddValue("o.id = ANY($?)", found)
	}

	countSQL := `
		SELECT COUNT(*)::int
		FROM orders.orders o
		` + filter.Where()

	headsSQL := `
		SELECT o.id, o.order_number, o.customer_id, o.customer_name, o.customer_email,
		       o.shipping_street, o.shipping_city, o.shipping_country, o.shipping_postal_code,
		       o.currency, o.total_amount, o.status, o.carrier, o.tracking_code,
		       o.rejection_reason, o.cancellation_reason, o.created_at_utc, o.updated_at_utc
		FROM orders.orders o
		` + filter.Where() + `
		ORDER BY o.created_at_utc DESC, o.id DESC
		LIMIT ` + filter.Placeholder(1) + ` OFFSET ` + filter.Placeholder(2)

	heads := make([]OrderResponse, 0)
	orderIDs := make([]uuid.UUID, 0)
	idxByID := make(map[uuid.UUID]int)

	batch := &pgx.Batch{}
	if term == "" {
		batch.Queue(countSQL, filter.Args()...).QueryRow(func(row pgx.Row) error {
			return row.Scan(&totalCount)
		})
	}
	batch.Queue(headsSQL, filter.Args(pageSize, offset)...).Query(func(rows pgx.Rows) error {
		for rows.Next() {
			var oid, cid uuid.UUID
			var r OrderResponse
			var createdAt, updatedAt time.Time
			if err := rows.Scan(
				&oid, &r.OrderNumber, &cid, &r.CustomerName, &r.CustomerEmail,
				&r.ShippingStreet, &r.ShippingCity, &r.ShippingCountry, &r.ShippingPostalCode,
				&r.Currency, &r.TotalAmount, &r.Status, &r.Carrier, &r.TrackingCode,
				&r.RejectionReason, &r.CancellationReason, &createdAt, &updatedAt,
			); err != nil {
				return err
			}
			r.ID = oid.String()
			r.CustomerID = cid.String()
			r.TotalAmount = domain.RoundMoney(r.TotalAmount)
			r.CreatedAtUTC = domain.FormatUTC(createdAt)
			r.UpdatedAtUTC = domain.FormatUTC(updatedAt)
			r.Items = make([]OrderItemResponse, 0)

			idxByID[oid] = len(heads)
			orderIDs = append(orderIDs, oid)
			heads = append(heads, r)
		}
		return nil
	})
	if err := conn.SendBatch(ctx, batch).Close(); err != nil {
		return domain.Result[domain.PagedList[OrderResponse]]{}, err
	}
	if len(heads) == 0 {
		return domain.Success(domain.NewPagedList(heads, page, pageSize, totalCount)), nil
	}

	const itemsSQL = `
		SELECT oi.order_id, oi.id, oi.product_id, oi.sku, oi.product_name, oi.quantity, oi.unit_price, oi.line_total
		FROM orders.order_items oi
		WHERE oi.order_id = ANY($1)
		ORDER BY oi.sku ASC`

	iRows, err := conn.Query(ctx, itemsSQL, orderIDs)
	if err != nil {
		return domain.Result[domain.PagedList[OrderResponse]]{}, err
	}
	defer iRows.Close()

	for iRows.Next() {
		var oid, iid, pid uuid.UUID
		var it OrderItemResponse
		if err := iRows.Scan(&oid, &iid, &pid, &it.SKU, &it.ProductName, &it.Quantity, &it.UnitPrice, &it.LineTotal); err != nil {
			return domain.Result[domain.PagedList[OrderResponse]]{}, err
		}
		it.ID = iid.String()
		it.ProductID = pid.String()
		it.UnitPrice = domain.RoundMoney(it.UnitPrice)
		it.LineTotal = domain.RoundMoney(it.LineTotal)
		if idx, ok := idxByID[oid]; ok {
			heads[idx].Items = append(heads[idx].Items, it)
		}
	}
	if err := iRows.Err(); err != nil {
		return domain.Result[domain.PagedList[OrderResponse]]{}, err
	}
	return domain.Success(domain.NewPagedList(heads, page, pageSize, totalCount)), nil
}

// GetOrdersEndpoint handles GET /api/orders. Customers without orders:manage only see their own orders.
func GetOrdersEndpoint(h *GetOrdersHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		principal, ok := auth.PrincipalFromContext(r.Context())
		if !ok {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}

		q := r.URL.Query()
		mineOnly, ok := web.FlagFromQuery(w, q, "mineOnly")
		if !ok {
			return
		}
		var customerID *uuid.UUID
		if mineOnly || !principal.HasPermission(PermOrdersManage) {
			cid := principal.UserID
			customerID = &cid
		}
		page, pageSize, ok := web.PagingFromQuery(w, q)
		if !ok {
			return
		}

		res, err := h.Handle(r.Context(), GetOrdersQuery{CustomerID: customerID, Status: q.Get("status"), Search: q.Get("search"), Page: page, PageSize: pageSize})
		if err != nil {
			web.WriteUnexpectedError(w, err)
			return
		}
		web.WriteJSON(w, http.StatusOK, res.Value())
	}
}
