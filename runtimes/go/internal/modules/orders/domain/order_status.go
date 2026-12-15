package domain

type OrderStatus string

const (
	OrderStatusPendingStock  OrderStatus = "PendingStock"
	OrderStatusConfirmed     OrderStatus = "Confirmed"
	OrderStatusShipped       OrderStatus = "Shipped"
	OrderStatusDelivered     OrderStatus = "Delivered"
	OrderStatusStockRejected OrderStatus = "StockRejected"
	OrderStatusCancelled     OrderStatus = "Cancelled"
	// OrderStatusCancellationPending: the customer asked to cancel; Shipments has not yet decided.
	OrderStatusCancellationPending OrderStatus = "CancellationPending"
)
