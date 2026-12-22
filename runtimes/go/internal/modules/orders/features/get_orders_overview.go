package features

import (
	"context"
	"net/http"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/auth"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/web"
)

type GetOrdersOverviewQuery struct {
	CustomerID *uuid.UUID
}

type OrdersOverviewResponse struct {
	TotalOrders              int `json:"totalOrders"`
	PendingStockCount        int `json:"pendingStockCount"`
	ConfirmedCount           int `json:"confirmedCount"`
	ShippedCount             int `json:"shippedCount"`
	DeliveredCount           int `json:"deliveredCount"`
	RejectedOrCancelledCount int `json:"rejectedOrCancelledCount"`
	// ConfirmedRevenueByCurrency never adds amounts in different currencies together.
	ConfirmedRevenueByCurrency []CurrencyAmountResponse `json:"confirmedRevenueByCurrency"`
}

// CurrencyAmountResponse is the revenue of one currency.
type CurrencyAmountResponse struct {
	Currency string       `json:"currency"`
	Amount   domain.Money `json:"amount"`
}

type GetOrdersOverviewHandler struct {
	pool *pgxpool.Pool
}

func NewGetOrdersOverviewHandler(pool *pgxpool.Pool) *GetOrdersOverviewHandler {
	return &GetOrdersOverviewHandler{pool: pool}
}

func (h *GetOrdersOverviewHandler) Handle(ctx context.Context, query GetOrdersOverviewQuery) (domain.Result[OrdersOverviewResponse], error) {
	var filter common.QueryFilter
	if query.CustomerID != nil {
		filter.AddValue("customer_id = $?", *query.CustomerID)
	}
	// One row per currency, so the counts and the revenue come out of one pass over the orders.
	sql := `
		SELECT
			currency,
			COUNT(*)::int,
			COUNT(*) FILTER (WHERE status = 'PendingStock')::int,
			COUNT(*) FILTER (WHERE status = 'Confirmed')::int,
			COUNT(*) FILTER (WHERE status = 'Shipped')::int,
			COUNT(*) FILTER (WHERE status = 'Delivered')::int,
			COUNT(*) FILTER (WHERE status IN ('StockRejected', 'CancellationPending', 'Cancelled'))::int,
			SUM(total_amount) FILTER (WHERE status IN ('Confirmed', 'Shipped', 'Delivered'))
		FROM orders.orders ` + filter.Where() + `
		GROUP BY currency
		ORDER BY currency`
	rows, err := h.pool.Query(ctx, sql, filter.Args()...)
	if err != nil {
		return domain.Result[OrdersOverviewResponse]{}, err
	}
	defer rows.Close()
	ov := OrdersOverviewResponse{ConfirmedRevenueByCurrency: make([]CurrencyAmountResponse, 0)}
	for rows.Next() {
		var currency string
		var counts OrdersOverviewResponse
		var revenue *domain.Money
		if err := rows.Scan(
			&currency,
			&counts.TotalOrders,
			&counts.PendingStockCount,
			&counts.ConfirmedCount,
			&counts.ShippedCount,
			&counts.DeliveredCount,
			&counts.RejectedOrCancelledCount,
			&revenue,
		); err != nil {
			return domain.Result[OrdersOverviewResponse]{}, err
		}
		ov.TotalOrders += counts.TotalOrders
		ov.PendingStockCount += counts.PendingStockCount
		ov.ConfirmedCount += counts.ConfirmedCount
		ov.ShippedCount += counts.ShippedCount
		ov.DeliveredCount += counts.DeliveredCount
		ov.RejectedOrCancelledCount += counts.RejectedOrCancelledCount
		if revenue != nil {
			ov.ConfirmedRevenueByCurrency = append(ov.ConfirmedRevenueByCurrency, CurrencyAmountResponse{
				Currency: currency,
				Amount:   domain.RoundMoney(*revenue),
			})
		}
	}
	if err := rows.Err(); err != nil {
		return domain.Result[OrdersOverviewResponse]{}, err
	}
	return domain.Success(ov), nil
}

// GetOrdersOverviewEndpoint handles GET /api/orders/overview.
func GetOrdersOverviewEndpoint(h *GetOrdersOverviewHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		customerID, ok := auth.CustomerScope(w, r, PermOrdersManage)
		if !ok {
			return
		}
		res, err := h.Handle(r.Context(), GetOrdersOverviewQuery{CustomerID: customerID})
		if err != nil {
			web.WriteUnexpectedError(w, err)
			return
		}
		web.WriteJSON(w, http.StatusOK, res.Value())
	}
}
