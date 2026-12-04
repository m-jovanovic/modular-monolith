package shipments

import (
	"context"
	"errors"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	shpapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application"
)

func formatOptUTC(t *time.Time) *string {
	if t == nil {
		return nil
	}
	s := domain.FormatUTC(*t)
	return &s
}

func (s *Store) QueryShipments(ctx context.Context, status string, customerID *uuid.UUID) ([]shpapp.ShipmentResponse, error) {
	var statusPtr *string
	if strings.TrimSpace(status) != "" {
		st := strings.TrimSpace(status)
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

	rows, err := s.pool.Query(ctx, headsSQL, statusPtr, customerID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	heads := make([]shpapp.ShipmentResponse, 0)
	shipmentIDs := make([]uuid.UUID, 0)
	idxByID := make(map[uuid.UUID]int)

	for rows.Next() {
		var sid, oid uuid.UUID
		var r shpapp.ShipmentResponse
		var createdAt time.Time
		var dispatchedAt, deliveredAt *time.Time
		if err := rows.Scan(
			&sid, &r.ShipmentNumber, &oid, &r.OrderNumber, &r.RecipientName,
			&r.ShippingStreet, &r.ShippingCity, &r.ShippingCountry, &r.ShippingPostalCode,
			&r.Status, &r.Carrier, &r.TrackingCode, &createdAt, &dispatchedAt, &deliveredAt,
		); err != nil {
			return nil, err
		}
		r.ID = sid.String()
		r.OrderID = oid.String()
		r.CreatedAtUTC = domain.FormatUTC(createdAt)
		r.DispatchedAtUTC = formatOptUTC(dispatchedAt)
		r.DeliveredAtUTC = formatOptUTC(deliveredAt)
		r.Items = make([]shpapp.ShipmentItemResponse, 0)

		idxByID[sid] = len(heads)
		shipmentIDs = append(shipmentIDs, sid)
		heads = append(heads, r)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if len(heads) == 0 {
		return heads, nil
	}

	const itemsSQL = `
		SELECT si.shipment_id, si.id, si.product_id, si.sku, si.product_name, si.quantity
		FROM shipments.shipment_items si
		WHERE si.shipment_id = ANY($1)
		ORDER BY si.sku ASC`

	iRows, err := s.pool.Query(ctx, itemsSQL, shipmentIDs)
	if err != nil {
		return nil, err
	}
	defer iRows.Close()

	for iRows.Next() {
		var sid, iid, pid uuid.UUID
		var it shpapp.ShipmentItemResponse
		if err := iRows.Scan(&sid, &iid, &pid, &it.SKU, &it.ProductName, &it.Quantity); err != nil {
			return nil, err
		}
		it.ID = iid.String()
		it.ProductID = pid.String()
		if idx, ok := idxByID[sid]; ok {
			heads[idx].Items = append(heads[idx].Items, it)
		}
	}
	return heads, iRows.Err()
}

func (s *Store) QueryShipmentByID(ctx context.Context, id uuid.UUID, customerID *uuid.UUID) (*shpapp.ShipmentResponse, error) {
	const headSQL = `
		SELECT s.id, s.shipment_number, s.order_id, s.order_number, s.recipient_name,
		       s.shipping_street, s.shipping_city, s.shipping_country, s.shipping_postal_code,
		       s.status, s.carrier, s.tracking_code, s.created_at_utc, s.dispatched_at_utc, s.delivered_at_utc
		FROM shipments.shipments s
		WHERE s.id = $1 AND ($2::uuid IS NULL OR s.customer_id = $2)`

	var sid, oid uuid.UUID
	var r shpapp.ShipmentResponse
	var createdAt time.Time
	var dispatchedAt, deliveredAt *time.Time
	err := s.pool.QueryRow(ctx, headSQL, id, customerID).Scan(
		&sid, &r.ShipmentNumber, &oid, &r.OrderNumber, &r.RecipientName,
		&r.ShippingStreet, &r.ShippingCity, &r.ShippingCountry, &r.ShippingPostalCode,
		&r.Status, &r.Carrier, &r.TrackingCode, &createdAt, &dispatchedAt, &deliveredAt,
	)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	r.ID = sid.String()
	r.OrderID = oid.String()
	r.CreatedAtUTC = domain.FormatUTC(createdAt)
	r.DispatchedAtUTC = formatOptUTC(dispatchedAt)
	r.DeliveredAtUTC = formatOptUTC(deliveredAt)

	const itemsSQL = `
		SELECT si.id, si.product_id, si.sku, si.product_name, si.quantity
		FROM shipments.shipment_items si
		WHERE si.shipment_id = $1
		ORDER BY si.sku ASC`

	rows, err := s.pool.Query(ctx, itemsSQL, id)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	items := make([]shpapp.ShipmentItemResponse, 0)
	for rows.Next() {
		var iid, pid uuid.UUID
		var it shpapp.ShipmentItemResponse
		if err := rows.Scan(&iid, &pid, &it.SKU, &it.ProductName, &it.Quantity); err != nil {
			return nil, err
		}
		it.ID = iid.String()
		it.ProductID = pid.String()
		items = append(items, it)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	r.Items = items
	return &r, nil
}
