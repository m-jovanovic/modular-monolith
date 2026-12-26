package features

import (
	"context"
	"errors"
	"net/http"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
)

type GetStockByProductQuery struct {
	ProductID uuid.UUID
}

type StockItemResponse struct {
	ID                string `json:"id"`
	ProductID         string `json:"productId"`
	SKU               string `json:"sku"`
	ProductName       string `json:"productName"`
	QuantityOnHand    int    `json:"quantityOnHand"`
	QuantityReserved  int    `json:"quantityReserved"`
	AvailableQuantity int    `json:"availableQuantity"`
	ReorderThreshold  int    `json:"reorderThreshold"`
	IsLowStock        bool   `json:"isLowStock"`
	IsDiscontinued    bool   `json:"isDiscontinued"`
	UpdatedAtUTC      string `json:"updatedAtUtc"`
}

type GetStockByProductHandler struct {
	pool *pgxpool.Pool
}

func NewGetStockByProductHandler(pool *pgxpool.Pool) *GetStockByProductHandler {
	return &GetStockByProductHandler{pool: pool}
}

func (h *GetStockByProductHandler) Handle(ctx context.Context, query GetStockByProductQuery) (domain.Result[StockItemResponse], error) {
	const sql = selectStockItem + " WHERE s.product_id = $1"
	item, err := scanStockItem(h.pool.QueryRow(ctx, sql, query.ProductID))
	if errors.Is(err, pgx.ErrNoRows) {
		return domain.Failure[StockItemResponse](invdomain.ErrStockItemNotFound(query.ProductID)), nil
	}
	if err != nil {
		return domain.Result[StockItemResponse]{}, err
	}
	return domain.Success(item), nil
}

func GetStockByProductEndpoint(h *GetStockByProductHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		productID, ok := web.ParsePathUUID(w, r, "productId")
		if !ok {
			return
		}
		res, err := h.Handle(r.Context(), GetStockByProductQuery{ProductID: productID})
		web.WriteOK(w, res, err)
	}
}

const selectStockItem = `
		SELECT s.id, s.product_id, s.sku, s.product_name, s.quantity_on_hand, s.quantity_reserved,
		       (s.quantity_on_hand - s.quantity_reserved), s.reorder_threshold,
		       ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued),
		       s.is_discontinued, s.updated_at_utc
		FROM inventory.stock_items s`

func scanStockItem(row pgx.Row) (StockItemResponse, error) {
	var id, pid uuid.UUID
	var r StockItemResponse
	var updatedAt time.Time
	err := row.Scan(
		&id, &pid, &r.SKU, &r.ProductName, &r.QuantityOnHand, &r.QuantityReserved,
		&r.AvailableQuantity, &r.ReorderThreshold, &r.IsLowStock, &r.IsDiscontinued, &updatedAt,
	)
	if err != nil {
		return StockItemResponse{}, err
	}
	r.ID = id.String()
	r.ProductID = pid.String()
	r.UpdatedAtUTC = domain.FormatUTC(updatedAt)
	return r, nil
}
