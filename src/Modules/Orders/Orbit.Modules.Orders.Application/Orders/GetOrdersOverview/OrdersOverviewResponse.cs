namespace Orbit.Modules.Orders.Application.Orders.GetOrdersOverview;

public sealed record OrdersOverviewResponse(
    int TotalOrders,
    int PendingStockCount,
    int ConfirmedCount,
    int ShippedCount,
    int DeliveredCount,
    int RejectedOrCancelledCount,
    decimal ConfirmedRevenue);
