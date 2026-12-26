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

type GetShipmentsQuery struct {
	CustomerID *uuid.UUID
	Status     string
	Search     string
	Page       int
	PageSize   int
}

type ShipmentItemResponse struct {
	ID          string `json:"id"`
	ProductID   string `json:"productId"`
	SKU         string `json:"sku"`
	ProductName string `json:"productName"`
	Quantity    int    `json:"quantity"`
}

type ShipmentResponse struct {
	ID                 string                 `json:"id"`
	ShipmentNumber     string                 `json:"shipmentNumber"`
	OrderID            string                 `json:"orderId"`
	OrderNumber        string                 `json:"orderNumber"`
	RecipientName      string                 `json:"recipientName"`
	ShippingStreet     string                 `json:"shippingStreet"`
	ShippingCity       string                 `json:"shippingCity"`
	ShippingCountry    string                 `json:"shippingCountry"`
	ShippingPostalCode string                 `json:"shippingPostalCode"`
	Status             string                 `json:"status"`
	Carrier            *string                `json:"carrier"`
	TrackingCode       *string                `json:"trackingCode"`
	CreatedAtUTC       string                 `json:"createdAtUtc"`
	DispatchedAtUTC    *string                `json:"dispatchedAtUtc"`
	DeliveredAtUTC     *string                `json:"deliveredAtUtc"`
	Items              []ShipmentItemResponse `json:"items"`
}

type GetShipmentsHandler struct {
	pool *pgxpool.Pool
}

func NewGetShipmentsHandler(pool *pgxpool.Pool) *GetShipmentsHandler {
	return &GetShipmentsHandler{pool: pool}
}

func (h *GetShipmentsHandler) Handle(ctx context.Context, query GetShipmentsQuery) (domain.Result[domain.PagedList[ShipmentResponse]], error) {
	var filter common.QueryFilter
	if st := strings.TrimSpace(query.Status); st != "" {
		filter.AddValue("s.status = $?", st)
	}
	if query.CustomerID != nil {
		filter.AddValue("s.customer_id = $?", *query.CustomerID)
	}
	term := strings.TrimSpace(query.Search)
	if term != "" {
		filter.AddValue("(s.order_number || ' ' || s.shipment_number || ' ' || s.recipient_name) COLLATE pg_c_utf8 ILIKE $?", "%"+term+"%")
	}

	page, pageSize, offset := domain.NormalizePaging(query.Page, query.PageSize)
	if term != "" && query.CustomerID == nil {
		done, err := common.StartTableScan(ctx)
		if err != nil {
			return domain.Result[domain.PagedList[ShipmentResponse]]{}, err
		}
		defer done()
	}

	// The whole read uses one pooled connection: the count and the page in one batch (one round trip),
	// then the lines of that page.
	conn, err := h.pool.Acquire(ctx)
	if err != nil {
		return domain.Result[domain.PagedList[ShipmentResponse]]{}, err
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
				SELECT COUNT(*)::int AS total, array_agg(s.id ORDER BY s.created_at_utc DESC, s.id DESC) AS ids
				FROM shipments.shipments s
				` + filter.Where() + `
			) t`
		var found []uuid.UUID
		if err := conn.QueryRow(ctx, searchSQL, filter.Args(pageSize, offset)...).Scan(&totalCount, &found); err != nil {
			return domain.Result[domain.PagedList[ShipmentResponse]]{}, err
		}
		filter, offset = common.QueryFilter{}, 0
		filter.AddValue("s.id = ANY($?)", found)
	}

	countSQL := `
		SELECT COUNT(*)::int FROM shipments.shipments s
		` + filter.Where()
	headsSQL := `
		SELECT s.id, s.shipment_number, s.order_id, s.order_number, s.recipient_name,
		       s.shipping_street, s.shipping_city, s.shipping_country, s.shipping_postal_code,
		       s.status, s.carrier, s.tracking_code, s.created_at_utc, s.dispatched_at_utc, s.delivered_at_utc
		FROM shipments.shipments s
		` + filter.Where() + `
		ORDER BY s.created_at_utc DESC, s.id DESC
		LIMIT ` + filter.Placeholder(1) + ` OFFSET ` + filter.Placeholder(2)

	heads := make([]ShipmentResponse, 0)
	shipmentIDs := make([]uuid.UUID, 0)
	idxByID := make(map[uuid.UUID]int)

	batch := &pgx.Batch{}
	if term == "" {
		batch.Queue(countSQL, filter.Args()...).QueryRow(func(row pgx.Row) error {
			return row.Scan(&totalCount)
		})
	}
	batch.Queue(headsSQL, filter.Args(pageSize, offset)...).Query(func(rows pgx.Rows) error {
		for rows.Next() {
			var sid, oid uuid.UUID
			var r ShipmentResponse
			var createdAt time.Time
			var dispatchedAt, deliveredAt *time.Time
			if err := rows.Scan(
				&sid, &r.ShipmentNumber, &oid, &r.OrderNumber, &r.RecipientName,
				&r.ShippingStreet, &r.ShippingCity, &r.ShippingCountry, &r.ShippingPostalCode,
				&r.Status, &r.Carrier, &r.TrackingCode, &createdAt, &dispatchedAt, &deliveredAt,
			); err != nil {
				return err
			}
			r.ID = sid.String()
			r.OrderID = oid.String()
			r.CreatedAtUTC = domain.FormatUTC(createdAt)
			r.DispatchedAtUTC = formatOptionalUTC(dispatchedAt)
			r.DeliveredAtUTC = formatOptionalUTC(deliveredAt)
			r.Items = make([]ShipmentItemResponse, 0)
			idxByID[sid] = len(heads)
			shipmentIDs = append(shipmentIDs, sid)
			heads = append(heads, r)
		}
		return nil
	})
	if err := conn.SendBatch(ctx, batch).Close(); err != nil {
		return domain.Result[domain.PagedList[ShipmentResponse]]{}, err
	}
	if len(heads) == 0 {
		return domain.Success(domain.NewPagedList(heads, page, pageSize, totalCount)), nil
	}

	const itemsSQL = `
		SELECT si.shipment_id, si.id, si.product_id, si.sku, si.product_name, si.quantity
		FROM shipments.shipment_items si
		WHERE si.shipment_id = ANY($1)
		ORDER BY si.sku ASC`

	iRows, err := conn.Query(ctx, itemsSQL, shipmentIDs)
	if err != nil {
		return domain.Result[domain.PagedList[ShipmentResponse]]{}, err
	}
	defer iRows.Close()
	for iRows.Next() {
		var sid, iid, pid uuid.UUID
		var it ShipmentItemResponse
		if err := iRows.Scan(&sid, &iid, &pid, &it.SKU, &it.ProductName, &it.Quantity); err != nil {
			return domain.Result[domain.PagedList[ShipmentResponse]]{}, err
		}
		it.ID = iid.String()
		it.ProductID = pid.String()
		if idx, ok := idxByID[sid]; ok {
			heads[idx].Items = append(heads[idx].Items, it)
		}
	}
	if err := iRows.Err(); err != nil {
		return domain.Result[domain.PagedList[ShipmentResponse]]{}, err
	}
	return domain.Success(domain.NewPagedList(heads, page, pageSize, totalCount)), nil
}

func formatOptionalUTC(t *time.Time) *string {
	if t == nil {
		return nil
	}
	s := domain.FormatUTC(*t)
	return &s
}

// GetShipmentsEndpoint handles GET /api/shipments.
func GetShipmentsEndpoint(h *GetShipmentsHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		customerID, ok := auth.CustomerScope(w, r, PermShipmentsManage)
		if !ok {
			return
		}
		q := r.URL.Query()
		page, pageSize, ok := web.PagingFromQuery(w, q)
		if !ok {
			return
		}
		res, err := h.Handle(r.Context(), GetShipmentsQuery{Status: q.Get("status"), Search: q.Get("search"), CustomerID: customerID, Page: page, PageSize: pageSize})
		if err != nil {
			web.WriteUnexpectedError(w, err)
			return
		}
		web.WriteJSON(w, http.StatusOK, res.Value())
	}
}
