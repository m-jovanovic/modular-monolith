using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata.Builders;
using Orbit.Modules.Users.Domain.Users;

namespace Orbit.Modules.Users.Infrastructure.Users;

internal sealed class PermissionConfiguration : IEntityTypeConfiguration<Permission>
{
    public void Configure(EntityTypeBuilder<Permission> builder)
    {
        builder.ToTable("permissions");
        builder.HasKey(p => p.Code);
        builder.Property(p => p.Code).HasMaxLength(100);

        builder.HasData(
            Permission.GetUser,
            Permission.ModifyUser,
            Permission.ReadCatalog,
            Permission.ModifyCatalog,
            Permission.ReadInventory,
            Permission.ModifyInventory,
            Permission.ReadOrders,
            Permission.CreateOrders,
            Permission.ManageOrders,
            Permission.ReadShipments,
            Permission.ManageShipments,
            Permission.ReadSystem);
    }
}
