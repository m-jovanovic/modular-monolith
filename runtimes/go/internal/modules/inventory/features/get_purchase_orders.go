package features

import (
	"context"
	"net/http"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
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

func (h *GetPurchaseOrdersHandler) Handle(ctx context.Context, page, pageSize int) (domain.PagedList[PurchaseOrderResponse], error) {
	page, pageSize, offset := domain.NormalizePaging(page, pageSize)
	var totalCount int
	if err := h.pool.QueryRow(ctx, `SELECT COUNT(*)::int FROM inventory.purchase_orders`).Scan(&totalCount); err != nil {
		return domain.PagedList[PurchaseOrderResponse]{}, err
	}
	items, err := queryPurchaseOrders(ctx, h.pool, pageSize, offset)
	if err != nil {
		return domain.PagedList[PurchaseOrderResponse]{}, err
	}
	return domain.NewPagedList(items, page, pageSize, totalCount), nil
}

func GetPurchaseOrdersEndpoint(h *GetPurchaseOrdersHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		page, pageSize := web.PagingFromQuery(r)
		result, err := h.Handle(r.Context(), page, pageSize)
		if err != nil {
			web.WriteUnexpectedError(w, err)
			return
		}

		web.WriteJSON(w, http.StatusOK, result)
	}
}

func queryPurchaseOrders(ctx context.Context, pool *pgxpool.Pool, limit, offset int) ([]PurchaseOrderResponse, error) {
	rows, err := pool.Query(ctx, `SELECT p.id, p.product_id, s.sku, s.product_name, p.supplier, p.ordered_quantity,
        p.received_quantity, p.status, p.created_at_utc, p.updated_at_utc
        FROM inventory.purchase_orders p JOIN inventory.stock_items s ON s.product_id=p.product_id
        ORDER BY p.created_at_utc DESC, p.id DESC
        LIMIT $1 OFFSET $2`, limit, offset)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	result := make([]PurchaseOrderResponse, 0)
	for rows.Next() {
		var order PurchaseOrderResponse
		err := rows.Scan(&order.ID, &order.ProductID, &order.SKU, &order.ProductName, &order.Supplier, &order.OrderedQuantity, &order.ReceivedQuantity, &order.Status, &order.CreatedAtUTC, &order.UpdatedAtUTC)
		if err != nil {
			return nil, err
		}
		result = append(result, order)
	}
	return result, rows.Err()
}
