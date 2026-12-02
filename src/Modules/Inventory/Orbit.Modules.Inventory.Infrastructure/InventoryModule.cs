using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata.Builders;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Orbit.Common.Infrastructure;
using Orbit.Common.Infrastructure.Inbox;
using Orbit.Common.Infrastructure.Outbox;
using Orbit.Common.Infrastructure.Pipeline;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Modules.Catalog.IntegrationEvents;
using Orbit.Modules.Inventory.Application;
using Orbit.Modules.Inventory.Domain.Stock;
using Orbit.Modules.Orders.IntegrationEvents;
using Orbit.Modules.Shipments.IntegrationEvents;

namespace Orbit.Modules.Inventory.Infrastructure;

public static class Schemas
{
    public const string Inventory = "inventory";
}

public sealed class InventoryDbContext(DbContextOptions<InventoryDbContext> options)
    : DbContext(options), IInventoryUnitOfWork
{
    internal DbSet<StockItem> StockItems => Set<StockItem>();

    internal DbSet<StockMovement> StockMovements => Set<StockMovement>();

    internal DbSet<StockReservation> StockReservations => Set<StockReservation>();

    protected override void OnModelCreating(ModelBuilder modelBuilder)
    {
        modelBuilder.HasDefaultSchema(Schemas.Inventory);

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

internal sealed class StockReservationConfiguration : IEntityTypeConfiguration<StockReservation>
{
    public void Configure(EntityTypeBuilder<StockReservation> builder)
    {
        builder.ToTable("stock_reservations");
        builder.HasKey(r => r.Id);

        builder.Property(r => r.OrderNumber).HasMaxLength(40).IsRequired();
        builder.Property(r => r.RecipientName).HasMaxLength(200).IsRequired();
        builder.Property(r => r.ShippingStreet).HasMaxLength(250).IsRequired();
        builder.Property(r => r.ShippingCity).HasMaxLength(100).IsRequired();
        builder.Property(r => r.ShippingCountry).HasMaxLength(100).IsRequired();
        builder.Property(r => r.ShippingPostalCode).HasMaxLength(30).IsRequired();
        builder.Property(r => r.RejectionReason).HasMaxLength(1000);
        builder.Property(r => r.Status)
            .HasConversion<string>()
            .HasMaxLength(30)
            .IsRequired();

        builder.HasMany(r => r.Lines)
            .WithOne()
            .HasForeignKey(l => l.StockReservationId)
            .OnDelete(DeleteBehavior.Cascade);

        builder.Navigation(r => r.Lines).UsePropertyAccessMode(PropertyAccessMode.Field);

        builder.HasIndex(r => r.OrderId).IsUnique();
    }
}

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

internal sealed class StockRepository(InventoryDbContext dbContext) : IStockRepository
{
    public async Task<StockItem?> GetByProductIdAsync(Guid productId, CancellationToken cancellationToken = default) =>
        await dbContext.StockItems.SingleOrDefaultAsync(s => s.ProductId == productId, cancellationToken);

    public async Task<IReadOnlyDictionary<Guid, StockItem>> GetByProductIdsForUpdateAsync(
        IReadOnlyCollection<Guid> productIds,
        CancellationToken cancellationToken = default)
    {
        if (productIds.Count == 0)
        {
            return new Dictionary<Guid, StockItem>();
        }

        Guid[] orderedIds = productIds.OrderBy(id => id).ToArray();

        List<StockItem> locked = await dbContext.StockItems
            .FromSql(
                $"SELECT *, xmin FROM inventory.stock_items WHERE product_id = ANY({orderedIds}) ORDER BY product_id FOR UPDATE")
            .ToListAsync(cancellationToken);

        return locked.ToDictionary(s => s.ProductId);
    }

    public async Task<StockReservation?> GetReservationByOrderIdAsync(
        Guid orderId,
        CancellationToken cancellationToken = default) =>
        await dbContext.StockReservations
            .Include(r => r.Lines)
            .SingleOrDefaultAsync(r => r.OrderId == orderId, cancellationToken);

    public void InsertStockItem(StockItem item) => dbContext.StockItems.Add(item);

    public void InsertMovement(StockMovement movement) => dbContext.StockMovements.Add(movement);

    public void InsertReservation(StockReservation reservation) => dbContext.StockReservations.Add(reservation);
}

public static class InventoryModule
{
    public static IServiceCollection AddInventoryModule(
        this IServiceCollection services,
        IConfiguration configuration)
    {
        services.AddModuleApplication(Application.AssemblyReference.Assembly);
        services.AddEndpoints(Presentation.AssemblyReference.Assembly);

        services.AddModuleDatabase<InventoryDbContext>(
            configuration,
            moduleName: "Inventory",
            schemaName: Schemas.Inventory,
            domainAssembly: typeof(StockItem).Assembly);

        services.AddScoped<IStockRepository, StockRepository>();
        services.AddScoped<IInventoryUnitOfWork>(sp => sp.GetRequiredService<InventoryDbContext>());

        services.AddIdempotentIntegrationEventHandler<
            ProductPublishedIntegrationEvent,
            ProductPublishedIntegrationEventHandler,
            InventoryDbContext>("inventory.product-published");

        services.AddIdempotentIntegrationEventHandler<
            ProductDiscontinuedIntegrationEvent,
            ProductDiscontinuedIntegrationEventHandler,
            InventoryDbContext>("inventory.product-discontinued");

        services.AddIdempotentIntegrationEventHandler<
            OrderPlacedIntegrationEvent,
            OrderPlacedIntegrationEventHandler,
            InventoryDbContext>("inventory.order-placed");

        services.AddIdempotentIntegrationEventHandler<
            OrderCancelledIntegrationEvent,
            OrderCancelledIntegrationEventHandler,
            InventoryDbContext>("inventory.order-cancelled");

        services.AddIdempotentIntegrationEventHandler<
            ShipmentDispatchedIntegrationEvent,
            ShipmentDispatchedIntegrationEventHandler,
            InventoryDbContext>("inventory.shipment-dispatched");

        return services;
    }
}
