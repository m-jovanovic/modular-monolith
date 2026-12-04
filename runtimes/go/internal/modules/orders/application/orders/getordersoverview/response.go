package getordersoverview

type OrdersOverviewResponse struct {
	TotalOrders              int     `json:"totalOrders"`
	PendingStockCount        int     `json:"pendingStockCount"`
	ConfirmedCount           int     `json:"confirmedCount"`
	ShippedCount             int     `json:"shippedCount"`
	DeliveredCount           int     `json:"deliveredCount"`
	RejectedOrCancelledCount int     `json:"rejectedOrCancelledCount"`
	ConfirmedRevenue         float64 `json:"confirmedRevenue"`
}
