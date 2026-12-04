using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata.Builders;
using Orbit.Modules.Inventory.Domain.PurchaseOrders;

namespace Orbit.Modules.Inventory.Infrastructure.PurchaseOrders;

internal sealed class PurchaseOrderReceiptConfiguration : IEntityTypeConfiguration<PurchaseOrderReceipt>
{
    public void Configure(EntityTypeBuilder<PurchaseOrderReceipt> builder)
    {
        builder.ToTable("purchase_order_receipts", table =>
            table.HasCheckConstraint("purchase_order_receipts_quantity_check", "quantity BETWEEN 1 AND 1000000"));
        builder.HasKey(r => new { r.PurchaseOrderId, r.ReceiptReference });
        builder.Property(r => r.ReceiptReference).HasMaxLength(PurchaseOrder.ReferenceMaxLength);
        builder.HasOne<PurchaseOrder>().WithMany().HasForeignKey(r => r.PurchaseOrderId);
    }
}
