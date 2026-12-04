using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata.Builders;
using Orbit.Modules.Inventory.Domain.Stock;

namespace Orbit.Modules.Inventory.Infrastructure.Stock;

internal sealed class StockMovementConfiguration : IEntityTypeConfiguration<StockMovement>
{
    public void Configure(EntityTypeBuilder<StockMovement> builder)
    {
        builder.ToTable("stock_movements");
        builder.HasKey(m => m.Id);

        builder.Property(m => m.Sku).HasMaxLength(40).IsRequired();
        builder.Property(m => m.Reference).HasMaxLength(250).IsRequired();
        builder.Property(m => m.MovementType)
            .HasConversion<string>()
            .HasMaxLength(30)
            .IsRequired();

        builder.HasIndex(m => new { m.ProductId, m.OccurredAtUtc });
    }
}
