using Microsoft.EntityFrameworkCore;
using Orbit.Modules.Inventory.Domain.PurchaseOrders;

namespace Orbit.Modules.Inventory.Infrastructure.PurchaseOrders;

internal sealed class PurchaseOrderRepository(InventoryDbContext db) : IPurchaseOrderRepository
{
    public void Insert(PurchaseOrder order) => db.Set<PurchaseOrder>().Add(order);
    public void InsertReceipt(PurchaseOrderReceipt receipt) => db.Set<PurchaseOrderReceipt>().Add(receipt);

    public Task<PurchaseOrder?> GetForUpdateAsync(Guid id, CancellationToken cancellationToken) =>
        db.Set<PurchaseOrder>()
            .FromSql($"SELECT *, xmin FROM inventory.purchase_orders WHERE id = {id} FOR UPDATE")
            .SingleOrDefaultAsync(cancellationToken);

    public Task<PurchaseOrderReceipt?> GetReceiptAsync(Guid id, string reference, CancellationToken cancellationToken) =>
        db.Set<PurchaseOrderReceipt>().SingleOrDefaultAsync(
            r => r.PurchaseOrderId == id && r.ReceiptReference == reference, cancellationToken);
}
