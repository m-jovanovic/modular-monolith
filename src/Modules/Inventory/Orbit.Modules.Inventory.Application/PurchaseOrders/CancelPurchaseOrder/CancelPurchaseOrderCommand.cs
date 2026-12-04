using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Inventory.Application.PurchaseOrders.CancelPurchaseOrder;

public sealed record CancelPurchaseOrderCommand(Guid Id) : ICommand;
