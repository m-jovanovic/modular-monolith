using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Inventory.Application.PurchaseOrders.CreatePurchaseOrder;

public sealed record CreatePurchaseOrderCommand(Guid ProductId, string Supplier, int Quantity) : ICommand<Guid>;
