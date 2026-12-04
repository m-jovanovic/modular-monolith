using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata.Builders;
using Orbit.Modules.Inventory.Domain.PurchaseOrders;
using Orbit.Modules.Inventory.Domain.Stock;

namespace Orbit.Modules.Inventory.Infrastructure.PurchaseOrders;

internal sealed class PurchaseOrderConfiguration : IEntityTypeConfiguration<PurchaseOrder>
{
    public void Configure(EntityTypeBuilder<PurchaseOrder> builder)
    {
        builder.ToTable("purchase_orders", table =>
        {
            table.HasCheckConstraint("purchase_orders_ordered_quantity_check", "ordered_quantity BETWEEN 1 AND 1000000");
            table.HasCheckConstraint("purchase_orders_received_quantity_check", "received_quantity BETWEEN 0 AND ordered_quantity");
            table.HasCheckConstraint("purchase_orders_status_check", "status IN ('Open', 'PartiallyReceived', 'Received', 'Cancelled')");
        });
        builder.HasKey(p => p.Id);
        builder.Property(p => p.Supplier).HasMaxLength(PurchaseOrder.SupplierMaxLength);
        builder.Property(p => p.Status).HasConversion<string>().HasMaxLength(30);
        builder.Property<uint>("xmin").IsRowVersion();
        builder.HasOne<StockItem>().WithMany().HasForeignKey(p => p.ProductId)
            .HasPrincipalKey(s => s.ProductId).OnDelete(DeleteBehavior.Restrict);
        builder.HasIndex(p => p.CreatedAtUtc);
    }
}
