using Orbit.Common.Domain;

namespace Orbit.Modules.Inventory.Domain.PurchaseOrders;

public sealed class PurchaseOrder : Entity
{
    public const int MaxQuantity = 1_000_000;
    public const int SupplierMaxLength = 120;
    public const int ReferenceMaxLength = 100;

    private PurchaseOrder() { }

    public Guid Id { get; private set; }
    public Guid ProductId { get; private set; }
    public string Supplier { get; private set; } = string.Empty;
    public int OrderedQuantity { get; private set; }
    public int ReceivedQuantity { get; private set; }
    public PurchaseOrderStatus Status { get; private set; }
    public DateTime CreatedAtUtc { get; private set; }
    public DateTime UpdatedAtUtc { get; private set; }

    public static Result<PurchaseOrder> Open(Guid productId, string supplier, int quantity, DateTime utcNow)
    {
        if (quantity is <= 0 or > MaxQuantity || string.IsNullOrWhiteSpace(supplier) ||
            supplier.Trim().Length > SupplierMaxLength)
        {
            return PurchaseOrderErrors.InvalidOrder;
        }

        return new PurchaseOrder
        {
            Id = Guid.NewGuid(),
            ProductId = productId,
            Supplier = supplier.Trim(),
            OrderedQuantity = quantity,
            Status = PurchaseOrderStatus.Open,
            CreatedAtUtc = utcNow,
            UpdatedAtUtc = utcNow
        };
    }

    public Result<PurchaseOrderReceipt> Receive(string reference, int quantity, DateTime utcNow)
    {
        if (Status is PurchaseOrderStatus.Received or PurchaseOrderStatus.Cancelled)
        {
            return PurchaseOrderErrors.Closed;
        }

        if (quantity is <= 0 or > MaxQuantity || string.IsNullOrWhiteSpace(reference) ||
            reference.Trim().Length > ReferenceMaxLength)
        {
            return PurchaseOrderErrors.InvalidReceipt;
        }

        if (quantity > OrderedQuantity - ReceivedQuantity)
        {
            return PurchaseOrderErrors.OverReceipt;
        }

        ReceivedQuantity += quantity;
        Status = ReceivedQuantity == OrderedQuantity ? PurchaseOrderStatus.Received : PurchaseOrderStatus.PartiallyReceived;
        UpdatedAtUtc = utcNow;
        return new PurchaseOrderReceipt(Id, reference.Trim(), quantity);
    }

    public Result Cancel(DateTime utcNow)
    {
        if (Status == PurchaseOrderStatus.Received)
        {
            return PurchaseOrderErrors.Closed;
        }

        if (Status != PurchaseOrderStatus.Cancelled)
        {
            Status = PurchaseOrderStatus.Cancelled;
            UpdatedAtUtc = utcNow;
        }

        return Result.Success();
    }
}
