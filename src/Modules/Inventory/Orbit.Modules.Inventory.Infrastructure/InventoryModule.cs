using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Orbit.Common.Infrastructure;
using Orbit.Common.Infrastructure.Pipeline;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Modules.Catalog.IntegrationEvents;
using Orbit.Modules.Inventory.Application.Reservations.CommitDispatchedStock;
using Orbit.Modules.Inventory.Application.Reservations.ReleaseOrderStock;
using Orbit.Modules.Inventory.Application.Reservations.ReserveOrderStock;
using Orbit.Modules.Inventory.Application.Stock.MarkStockDiscontinued;
using Orbit.Modules.Inventory.Application.Stock.ProvisionStockItem;
using Orbit.Modules.Inventory.Domain.Abstractions;
using Orbit.Modules.Inventory.Domain.PurchaseOrders;
using Orbit.Modules.Inventory.Infrastructure.PurchaseOrders;
using Orbit.Modules.Inventory.Domain.Stock;
using Orbit.Modules.Inventory.Infrastructure.Stock;
using Orbit.Modules.Orders.IntegrationEvents;
using Orbit.Modules.Shipments.IntegrationEvents;

namespace Orbit.Modules.Inventory.Infrastructure;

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
        services.AddScoped<IPurchaseOrderRepository, PurchaseOrderRepository>();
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
