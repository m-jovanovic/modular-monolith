using Microsoft.EntityFrameworkCore;
using Orbit.Common.Infrastructure.Inbox;
using Orbit.Common.Infrastructure.Outbox;
using Orbit.Modules.Inventory.Domain.Abstractions;
using Orbit.Modules.Inventory.Domain.Reservations;
using Orbit.Modules.Inventory.Domain.Stock;
using Orbit.Modules.Inventory.Infrastructure.Reservations;
using Orbit.Modules.Inventory.Infrastructure.Stock;

namespace Orbit.Modules.Inventory.Infrastructure;

public sealed class InventoryDbContext(DbContextOptions<InventoryDbContext> options)
    : DbContext(options), IInventoryUnitOfWork
{
    internal DbSet<StockItem> StockItems => Set<StockItem>();

    internal DbSet<StockMovement> StockMovements => Set<StockMovement>();

    internal DbSet<StockReservation> StockReservations => Set<StockReservation>();

    protected override void OnModelCreating(ModelBuilder modelBuilder)
    {
        modelBuilder.HasDefaultSchema(Schemas.Inventory);
        modelBuilder.SharedTypeEntity<Dictionary<string, object>>("CancelledOrder", table =>
        {
            table.ToTable("cancelled_orders");
            table.IndexerProperty<Guid>("OrderId").HasColumnName("order_id").ValueGeneratedNever();
            table.HasKey("OrderId");
        });

        modelBuilder.ApplyConfiguration(new OutboxMessageConfiguration());
        modelBuilder.ApplyConfiguration(new OutboxMessageConsumerConfiguration());
        modelBuilder.ApplyConfiguration(new InboxMessageConfiguration());
        modelBuilder.ApplyConfiguration(new InboxMessageConsumerConfiguration());

        modelBuilder.ApplyConfiguration(new StockItemConfiguration());
        modelBuilder.ApplyConfiguration(new StockMovementConfiguration());
        modelBuilder.ApplyConfiguration(new StockReservationConfiguration());
        modelBuilder.ApplyConfiguration(new StockReservationLineConfiguration());
    }
}
