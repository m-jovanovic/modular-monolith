using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata.Builders;
using Orbit.Modules.Inventory.Domain.Reservations;

namespace Orbit.Modules.Inventory.Infrastructure.Reservations;

internal sealed class StockReservationLineConfiguration : IEntityTypeConfiguration<StockReservationLine>
{
    public void Configure(EntityTypeBuilder<StockReservationLine> builder)
    {
        builder.ToTable("stock_reservation_lines");
        builder.HasKey(l => l.Id);

        builder.Property(l => l.Sku).HasMaxLength(40).IsRequired();
        builder.Property(l => l.ProductName).HasMaxLength(200).IsRequired();
    }
}
