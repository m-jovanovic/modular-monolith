package features

import (
	"context"
	"net/http"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/auth"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
)

type GetShipmentsQuery struct {
	CustomerID *uuid.UUID
	Status     string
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

func (h *GetShipmentsHandler) Handle(ctx context.Context, query GetShipmentsQuery) (domain.Result[[]ShipmentResponse], error) {
	var statusPtr *string
	if st := strings.TrimSpace(query.Status); st != "" {
		statusPtr = &st
	}

	const headsSQL = `
		SELECT s.id, s.shipment_number, s.order_id, s.order_number, s.recipient_name,
		       s.shipping_street, s.shipping_city, s.shipping_country, s.shipping_postal_code,
		       s.status, s.carrier, s.tracking_code, s.created_at_utc, s.dispatched_at_utc, s.delivered_at_utc
		FROM shipments.shipments s
		WHERE ($1::text IS NULL OR s.status = $1) AND ($2::uuid IS NULL OR s.customer_id = $2)
		ORDER BY s.created_at_utc DESC
		LIMIT 100`

	rows, err := h.pool.Query(ctx, headsSQL, statusPtr, query.CustomerID)
	if err != nil {
		return domain.Result[[]ShipmentResponse]{}, err
	}
	defer rows.Close()

	heads := make([]ShipmentResponse, 0)
	shipmentIDs := make([]uuid.UUID, 0)
	idxByID := make(map[uuid.UUID]int)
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
			return domain.Result[[]ShipmentResponse]{}, err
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
	if err := rows.Err(); err != nil {
		return domain.Result[[]ShipmentResponse]{}, err
	}
	if len(heads) == 0 {
		return domain.Success(heads), nil
	}

	const itemsSQL = `
		SELECT si.shipment_id, si.id, si.product_id, si.sku, si.product_name, si.quantity
		FROM shipments.shipment_items si
		WHERE si.shipment_id = ANY($1)
		ORDER BY si.sku ASC`

	iRows, err := h.pool.Query(ctx, itemsSQL, shipmentIDs)
	if err != nil {
		return domain.Result[[]ShipmentResponse]{}, err
	}
	defer iRows.Close()
	for iRows.Next() {
		var sid, iid, pid uuid.UUID
		var it ShipmentItemResponse
		if err := iRows.Scan(&sid, &iid, &pid, &it.SKU, &it.ProductName, &it.Quantity); err != nil {
			return domain.Result[[]ShipmentResponse]{}, err
		}
		it.ID = iid.String()
		it.ProductID = pid.String()
		if idx, ok := idxByID[sid]; ok {
			heads[idx].Items = append(heads[idx].Items, it)
		}
	}
	if err := iRows.Err(); err != nil {
		return domain.Result[[]ShipmentResponse]{}, err
	}
	return domain.Success(heads), nil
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
		res, err := h.Handle(r.Context(), GetShipmentsQuery{Status: r.URL.Query().Get("status"), CustomerID: customerID})
		if err != nil {
			web.WriteUnexpectedError(w, err)
			return
		}
		web.WriteJSON(w, http.StatusOK, res.Value())
	}
}
