using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Inventory.Application.PurchaseOrders.ReceivePurchaseOrder;

public sealed record ReceivePurchaseOrderCommand(Guid Id, int Quantity, string ReceiptReference) : ICommand;
