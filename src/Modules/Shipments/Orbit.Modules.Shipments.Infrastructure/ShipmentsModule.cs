using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata.Builders;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Orbit.Common.Infrastructure;
using Orbit.Common.Infrastructure.Inbox;
using Orbit.Common.Infrastructure.Outbox;
using Orbit.Common.Infrastructure.Pipeline;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Modules.Inventory.IntegrationEvents;
using Orbit.Modules.Orders.IntegrationEvents;
using Orbit.Modules.Shipments.Application;
using Orbit.Modules.Shipments.Domain.Shipments;

namespace Orbit.Modules.Shipments.Infrastructure;

public static class Schemas
{
    public const string Shipments = "shipments";
}

public sealed class ShipmentsDbContext(DbContextOptions<ShipmentsDbContext> options)
    : DbContext(options), IShipmentsUnitOfWork
{
    internal DbSet<Shipment> Shipments => Set<Shipment>();

    protected override void OnModelCreating(ModelBuilder modelBuilder)
    {
        modelBuilder.HasDefaultSchema(Schemas.Shipments);

        modelBuilder.ApplyConfiguration(new OutboxMessageConfiguration());
        modelBuilder.ApplyConfiguration(new OutboxMessageConsumerConfiguration());
        modelBuilder.ApplyConfiguration(new InboxMessageConfiguration());
        modelBuilder.ApplyConfiguration(new InboxMessageConsumerConfiguration());

        modelBuilder.ApplyConfiguration(new ShipmentConfiguration());
        modelBuilder.ApplyConfiguration(new ShipmentItemConfiguration());
    }
}

internal sealed class ShipmentConfiguration : IEntityTypeConfiguration<Shipment>
{
    public void Configure(EntityTypeBuilder<Shipment> builder)
    {
        builder.ToTable("shipments");
        builder.HasKey(s => s.Id);

        builder.Property(s => s.ShipmentNumber).HasMaxLength(40).IsRequired();
        builder.Property(s => s.OrderNumber).HasMaxLength(40).IsRequired();
        builder.Property(s => s.RecipientName).HasMaxLength(200).IsRequired();
        builder.Property(s => s.ShippingStreet).HasMaxLength(250).IsRequired();
        builder.Property(s => s.ShippingCity).HasMaxLength(100).IsRequired();
        builder.Property(s => s.ShippingCountry).HasMaxLength(100).IsRequired();
        builder.Property(s => s.ShippingPostalCode).HasMaxLength(30).IsRequired();
        builder.Property(s => s.Carrier).HasMaxLength(80);
        builder.Property(s => s.TrackingCode).HasMaxLength(80);
        builder.Property(s => s.Status)
            .HasConversion<string>()
            .HasMaxLength(30)
            .IsRequired();

        builder.Property<uint>("xmin").IsRowVersion();

        builder.HasMany(s => s.Items)
            .WithOne()
            .HasForeignKey(i => i.ShipmentId)
            .OnDelete(DeleteBehavior.Cascade);

        builder.Navigation(s => s.Items).UsePropertyAccessMode(PropertyAccessMode.Field);

        builder.HasIndex(s => s.ShipmentNumber).IsUnique();
        builder.HasIndex(s => s.OrderId).IsUnique();
        builder.HasIndex(s => s.Status);
    }
}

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

internal sealed class ShipmentRepository(ShipmentsDbContext dbContext) : IShipmentRepository
{
    public async Task<Shipment?> GetByIdAsync(Guid id, CancellationToken cancellationToken = default) =>
        await dbContext.Shipments
            .Include(s => s.Items)
            .SingleOrDefaultAsync(s => s.Id == id, cancellationToken);

    public async Task<Shipment?> GetByOrderIdAsync(Guid orderId, CancellationToken cancellationToken = default) =>
        await dbContext.Shipments
            .Include(s => s.Items)
            .SingleOrDefaultAsync(s => s.OrderId == orderId, cancellationToken);

    public void Insert(Shipment shipment) => dbContext.Shipments.Add(shipment);
}

public static class ShipmentsModule
{
    public static IServiceCollection AddShipmentsModule(
        this IServiceCollection services,
        IConfiguration configuration)
    {
        services.AddModuleApplication(Application.AssemblyReference.Assembly);
        services.AddEndpoints(Presentation.AssemblyReference.Assembly);

        services.AddModuleDatabase<ShipmentsDbContext>(
            configuration,
            moduleName: "Shipments",
            schemaName: Schemas.Shipments,
            domainAssembly: typeof(Shipment).Assembly);

        services.AddScoped<IShipmentRepository, ShipmentRepository>();
        services.AddScoped<IShipmentsUnitOfWork>(sp => sp.GetRequiredService<ShipmentsDbContext>());

        services.AddIdempotentIntegrationEventHandler<
            OrderStockReservedIntegrationEvent,
            OrderStockReservedIntegrationEventHandler,
            ShipmentsDbContext>("shipments.order-stock-reserved");

        services.AddIdempotentIntegrationEventHandler<
            OrderCancelledIntegrationEvent,
            OrderCancelledIntegrationEventHandler,
            ShipmentsDbContext>("shipments.order-cancelled");

        return services;
    }
}
