namespace Orbit.Modules.Inventory.Domain.PurchaseOrders;

public interface IPurchaseOrderRepository
{
    void Insert(PurchaseOrder order);
    void InsertReceipt(PurchaseOrderReceipt receipt);
    Task<PurchaseOrder?> GetForUpdateAsync(Guid id, CancellationToken cancellationToken);
    Task<PurchaseOrderReceipt?> GetReceiptAsync(Guid id, string reference, CancellationToken cancellationToken);
}
