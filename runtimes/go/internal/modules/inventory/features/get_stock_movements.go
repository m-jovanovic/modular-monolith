package features

import (
	"context"
	"net/http"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
)

type GetStockMovementsQuery struct {
	ProductID *uuid.UUID
	Limit     int
}

type StockMovementResponse struct {
	ID            string `json:"id"`
	ProductID     string `json:"productId"`
	SKU           string `json:"sku"`
	MovementType  string `json:"movementType"`
	QuantityDelta int    `json:"quantityDelta"`
	Reference     string `json:"reference"`
	OccurredAtUTC string `json:"occurredAtUtc"`
}

type GetStockMovementsHandler struct {
	pool *pgxpool.Pool
}

func NewGetStockMovementsHandler(pool *pgxpool.Pool) *GetStockMovementsHandler {
	return &GetStockMovementsHandler{pool: pool}
}

func (h *GetStockMovementsHandler) Handle(ctx context.Context, query GetStockMovementsQuery) (domain.Result[[]StockMovementResponse], error) {
	items, err := queryStockMovements(ctx, h.pool, query.ProductID, min(max(query.Limit, 1), 200))
	if err != nil {
		return domain.Result[[]StockMovementResponse]{}, err
	}
	return domain.Success(items), nil
}

func GetStockMovementsEndpoint(h *GetStockMovementsHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		q := r.URL.Query()
		productID, ok := web.UUIDFromQuery(w, q, "productId")
		if !ok {
			return
		}
		limit, ok := web.IntFromQuery(w, q, "limit", 50)
		if !ok {
			return
		}
		res, err := h.Handle(r.Context(), GetStockMovementsQuery{ProductID: productID, Limit: limit})
		web.WriteOK(w, res, err)
	}
}

func queryStockMovements(ctx context.Context, pool *pgxpool.Pool, productID *uuid.UUID, limit int) ([]StockMovementResponse, error) {
	var filter common.QueryFilter
	if productID != nil {
		filter.AddValue("m.product_id = $?", *productID)
	}
	sql := `
		SELECT m.id, m.product_id, m.sku, m.movement_type, m.quantity_delta, m.reference, m.occurred_at_utc
		FROM inventory.stock_movements m
		` + filter.Where() + `
		ORDER BY m.occurred_at_utc DESC, m.sku ASC, m.movement_type ASC
		LIMIT ` + filter.Placeholder(1)

	rows, err := pool.Query(ctx, sql, filter.Args(limit)...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := make([]StockMovementResponse, 0)
	for rows.Next() {
		var id, pid uuid.UUID
		var r StockMovementResponse
		var occurredAt time.Time
		if err := rows.Scan(&id, &pid, &r.SKU, &r.MovementType, &r.QuantityDelta, &r.Reference, &occurredAt); err != nil {
			return nil, err
		}
		r.ID = id.String()
		r.ProductID = pid.String()
		r.OccurredAtUTC = domain.FormatUTC(occurredAt)
		out = append(out, r)
	}
	return out, rows.Err()
}
