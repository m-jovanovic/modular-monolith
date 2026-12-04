using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Orbit.Common.Infrastructure;
using Orbit.Common.Infrastructure.Pipeline;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Modules.Inventory.IntegrationEvents;
using Orbit.Modules.Orders.IntegrationEvents;
using Orbit.Modules.Shipments.Application.Shipments.CancelShipmentByOrder;
using Orbit.Modules.Shipments.Application.Shipments.CreateShipmentForOrder;
using Orbit.Modules.Shipments.Domain.Abstractions;
using Orbit.Modules.Shipments.Domain.Shipments;
using Orbit.Modules.Shipments.Infrastructure.Shipments;

namespace Orbit.Modules.Shipments.Infrastructure;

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
