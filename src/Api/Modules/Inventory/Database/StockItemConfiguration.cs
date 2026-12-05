using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata.Builders;
using ModularMonolith.Modules.Inventory.Domain.Stock;

namespace ModularMonolith.Modules.Inventory.Database;

internal sealed class StockItemConfiguration : IEntityTypeConfiguration<StockItem>
{
    public void Configure(EntityTypeBuilder<StockItem> builder)
    {
        builder.ToTable("stock_items");
        builder.HasKey(s => s.Id);

        builder.Property(s => s.Sku).HasMaxLength(40).IsRequired();
        builder.Property(s => s.ProductName).HasMaxLength(200).IsRequired();
        builder.Ignore(s => s.AvailableQuantity);

        builder.Property<uint>("xmin").IsRowVersion();

        builder.HasIndex(s => s.ProductId).IsUnique();
        builder.HasIndex(s => s.Sku).IsUnique();
    }
}
