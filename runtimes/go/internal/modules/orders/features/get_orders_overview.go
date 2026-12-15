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
	sql := `
		SELECT
			COUNT(*)::int,
			COUNT(*) FILTER (WHERE status = 'PendingStock')::int,
			COUNT(*) FILTER (WHERE status = 'Confirmed')::int,
			COUNT(*) FILTER (WHERE status = 'Shipped')::int,
			COUNT(*) FILTER (WHERE status = 'Delivered')::int,
			COUNT(*) FILTER (WHERE status IN ('StockRejected', 'CancellationPending', 'Cancelled'))::int
		FROM orders.orders ` + filter.Where()
	var ov OrdersOverviewResponse
	if err := h.pool.QueryRow(ctx, sql, filter.Args()...).Scan(
		&ov.TotalOrders,
		&ov.PendingStockCount,
		&ov.ConfirmedCount,
		&ov.ShippedCount,
		&ov.DeliveredCount,
		&ov.RejectedOrCancelledCount,
	); err != nil {
		return domain.Result[OrdersOverviewResponse]{}, err
	}

	filter.Add("status IN ('Confirmed', 'Shipped', 'Delivered')")
	revenueSQL := `
		SELECT currency, SUM(total_amount)
		FROM orders.orders ` + filter.Where() + `
		GROUP BY currency
		ORDER BY currency`
	rows, err := h.pool.Query(ctx, revenueSQL, filter.Args()...)
	if err != nil {
		return domain.Result[OrdersOverviewResponse]{}, err
	}
	defer rows.Close()
	ov.ConfirmedRevenueByCurrency = make([]CurrencyAmountResponse, 0)
	for rows.Next() {
		var revenue CurrencyAmountResponse
		if err := rows.Scan(&revenue.Currency, &revenue.Amount); err != nil {
			return domain.Result[OrdersOverviewResponse]{}, err
		}
		revenue.Amount = domain.RoundMoney(revenue.Amount)
		ov.ConfirmedRevenueByCurrency = append(ov.ConfirmedRevenueByCurrency, revenue)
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
