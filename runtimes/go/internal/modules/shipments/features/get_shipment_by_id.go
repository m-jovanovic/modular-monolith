package features

import (
	"context"
	"errors"
	"net/http"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/auth"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
)

type GetShipmentByIDQuery struct {
	CustomerID *uuid.UUID
	ShipmentID uuid.UUID
}

type GetShipmentByIDHandler struct {
	pool *pgxpool.Pool
}

func NewGetShipmentByIDHandler(pool *pgxpool.Pool) *GetShipmentByIDHandler {
	return &GetShipmentByIDHandler{pool: pool}
}

func (h *GetShipmentByIDHandler) Handle(ctx context.Context, query GetShipmentByIDQuery) (domain.Result[ShipmentResponse], error) {
	headSQL := `
		SELECT s.id, s.shipment_number, s.order_id, s.order_number, s.recipient_name,
		       s.shipping_street, s.shipping_city, s.shipping_country, s.shipping_postal_code,
		       s.status, s.carrier, s.tracking_code, s.created_at_utc, s.dispatched_at_utc, s.delivered_at_utc
		FROM shipments.shipments s
		WHERE s.id = $1`

	itemsSQL := `
		SELECT si.id, si.product_id, si.sku, si.product_name, si.quantity
		FROM shipments.shipment_items si
		WHERE si.shipment_id = $1`

	var r ShipmentResponse

	// The shipment and its lines go in one batch: one pooled connection and one round trip.
	batch := &pgx.Batch{}
	args := []any{query.ShipmentID}
	if query.CustomerID != nil {
		headSQL += " AND s.customer_id = $2"
		itemsSQL += " AND EXISTS (SELECT 1 FROM shipments.shipments s WHERE s.id = si.shipment_id AND s.customer_id = $2)"
		args = append(args, *query.CustomerID)
	}
	itemsSQL += " ORDER BY si.sku ASC"
	batch.Queue(headSQL, args...).QueryRow(func(row pgx.Row) error {
		_, err := scanShipmentHeader(row, &r)
		return err
	})
	batch.Queue(itemsSQL, args...).Query(func(rows pgx.Rows) error {
		for rows.Next() {
			var iid, pid uuid.UUID
			var it ShipmentItemResponse
			if err := rows.Scan(&iid, &pid, &it.SKU, &it.ProductName, &it.Quantity); err != nil {
				return err
			}
			it.ID = iid.String()
			it.ProductID = pid.String()
			r.Items = append(r.Items, it)
		}
		return nil
	})
	err := h.pool.SendBatch(ctx, batch).Close()
	if errors.Is(err, pgx.ErrNoRows) {
		return domain.Failure[ShipmentResponse](shpdomain.ErrShipmentNotFound(query.ShipmentID)), nil
	}
	if err != nil {
		return domain.Result[ShipmentResponse]{}, err
	}
	return domain.Success(r), nil
}

func scanShipmentHeader(row pgx.Row, r *ShipmentResponse) (uuid.UUID, error) {
	var sid, oid uuid.UUID
	var createdAt time.Time
	var dispatchedAt, deliveredAt *time.Time
	if err := row.Scan(
		&sid, &r.ShipmentNumber, &oid, &r.OrderNumber, &r.RecipientName,
		&r.ShippingStreet, &r.ShippingCity, &r.ShippingCountry, &r.ShippingPostalCode,
		&r.Status, &r.Carrier, &r.TrackingCode, &createdAt, &dispatchedAt, &deliveredAt,
	); err != nil {
		return uuid.Nil, err
	}
	r.ID = sid.String()
	r.OrderID = oid.String()
	r.CreatedAtUTC = domain.FormatUTC(createdAt)
	r.DispatchedAtUTC = formatOptionalUTC(dispatchedAt)
	r.DeliveredAtUTC = formatOptionalUTC(deliveredAt)
	r.Items = make([]ShipmentItemResponse, 0)
	return sid, nil
}

func GetShipmentByIDEndpoint(h *GetShipmentByIDHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, ok := web.ParsePathUUID(w, r, "id")
		if !ok {
			return
		}
		customerID, ok := auth.CustomerScope(w, r, PermShipmentsManage)
		if !ok {
			return
		}
		res, err := h.Handle(r.Context(), GetShipmentByIDQuery{ShipmentID: id, CustomerID: customerID})
		web.WriteOK(w, res, err)
	}
}
