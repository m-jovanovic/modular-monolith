using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Inventory.Application.PurchaseOrders.GetPurchaseOrders;

public sealed record GetPurchaseOrdersQuery : IQuery<IReadOnlyCollection<PurchaseOrderResponse>>;
