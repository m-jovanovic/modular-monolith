using Microsoft.EntityFrameworkCore;
using Orbit.Common.Inbox;
using Orbit.Common.Outbox;
using Orbit.Modules.Shipments.Database;
using Orbit.Modules.Shipments.Domain.Shipments;

namespace Orbit.Modules.Shipments.Database;

public sealed class ShipmentsDbContext(DbContextOptions<ShipmentsDbContext> options) : DbContext(options)
{
    internal DbSet<Shipment> Shipments => Set<Shipment>();

    internal Task LockOrderAsync(Guid orderId, CancellationToken cancellationToken) =>
        Database.ExecuteSqlAsync(
            $"SELECT pg_advisory_xact_lock(hashtextextended({orderId}::text, 0))",
            cancellationToken);

    internal Task<bool> WasOrderCancelledAsync(Guid orderId, CancellationToken cancellationToken) =>
        Database.SqlQuery<bool>($"SELECT EXISTS (SELECT 1 FROM shipments.cancelled_orders WHERE order_id = {orderId}) AS \"Value\"")
            .SingleAsync(cancellationToken);

    internal Task RecordCancellationAsync(Guid orderId, CancellationToken cancellationToken) =>
        Database.ExecuteSqlAsync(
            $"INSERT INTO shipments.cancelled_orders (order_id) VALUES ({orderId}) ON CONFLICT (order_id) DO NOTHING",
            cancellationToken);

    protected override void OnModelCreating(ModelBuilder modelBuilder)
    {
        modelBuilder.HasDefaultSchema(Schemas.Shipments);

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

        modelBuilder.ApplyConfiguration(new ShipmentConfiguration());
        modelBuilder.ApplyConfiguration(new ShipmentItemConfiguration());
    }
}
