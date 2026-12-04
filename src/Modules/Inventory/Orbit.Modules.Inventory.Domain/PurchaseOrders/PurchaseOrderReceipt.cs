namespace Orbit.Modules.Inventory.Domain.PurchaseOrders;

public sealed record PurchaseOrderReceipt(Guid PurchaseOrderId, string ReceiptReference, int Quantity);
