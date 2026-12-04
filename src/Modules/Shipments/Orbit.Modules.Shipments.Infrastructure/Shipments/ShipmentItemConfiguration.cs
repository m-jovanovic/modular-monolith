using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata.Builders;
using Orbit.Modules.Shipments.Domain.Shipments;

namespace Orbit.Modules.Shipments.Infrastructure.Shipments;

internal sealed class ShipmentItemConfiguration : IEntityTypeConfiguration<ShipmentItem>
{
    public void Configure(EntityTypeBuilder<ShipmentItem> builder)
    {
        builder.ToTable("shipment_items");
        builder.HasKey(i => i.Id);

        builder.Property(i => i.Sku).HasMaxLength(40).IsRequired();
        builder.Property(i => i.ProductName).HasMaxLength(200).IsRequired();
    }
}
