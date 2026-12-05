using FluentValidation;
using Microsoft.AspNetCore.Routing;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Orbit.Common.Outbox;
using Orbit.Common.Web;
using Orbit.Common;
using Orbit.Modules.Catalog.Contracts;
using Orbit.Modules.Inventory.Database;
using Orbit.Modules.Inventory.Domain.PurchaseOrders;
using Orbit.Modules.Inventory.Domain.Reservations;
using Orbit.Modules.Inventory.Domain.Stock;
using Orbit.Modules.Inventory.Features.Movements;
using Orbit.Modules.Inventory.Features.PurchaseOrders;
using Orbit.Modules.Inventory.Features.Reservations;
using Orbit.Modules.Inventory.Features.Stock;
using Orbit.Modules.Orders.Contracts;
using Orbit.Modules.Shipments.Contracts;

namespace Orbit.Modules.Inventory;

public static class InventoryModule
{
    public static IServiceCollection AddInventoryModule(
        this IServiceCollection services,
        IConfiguration configuration)
    {
        services.AddScoped<AdjustStockCommandHandler>();
        services.AddScoped<CancelPurchaseOrderCommandHandler>();
        services.AddScoped<CommitDispatchedStockCommandHandler>();
        services.AddScoped<CreatePurchaseOrderCommandHandler>();
        services.AddScoped<GetPurchaseOrdersQueryHandler>();
        services.AddScoped<GetStockByProductQueryHandler>();
        services.AddScoped<GetStockItemsQueryHandler>();
        services.AddScoped<GetStockMovementsQueryHandler>();
        services.AddScoped<MarkStockDiscontinuedCommandHandler>();
        services.AddScoped<ProvisionStockItemCommandHandler>();
        services.AddScoped<ReceivePurchaseOrderCommandHandler>();
        services.AddScoped<ReleaseOrderStockCommandHandler>();
        services.AddScoped<ReserveOrderStockCommandHandler>();
        services.AddScoped<RestockItemCommandHandler>();

        services.AddSingleton<IValidator<AdjustStockCommand>, AdjustStockCommandValidator>();
        services.AddSingleton<IValidator<CancelPurchaseOrderCommand>, CancelPurchaseOrderCommandValidator>();
        services.AddSingleton<IValidator<CreatePurchaseOrderCommand>, CreatePurchaseOrderCommandValidator>();
        services.AddSingleton<IValidator<ProvisionStockItemCommand>, ProvisionStockItemCommandValidator>();
        services.AddSingleton<IValidator<ReceivePurchaseOrderCommand>, ReceivePurchaseOrderCommandValidator>();
        services.AddSingleton<IValidator<RestockItemCommand>, RestockItemCommandValidator>();

        services.AddScoped<IDomainEventHandler<LowStockDetectedDomainEvent>, LowStockDetectedDomainEventHandler>();
        services.AddScoped<IDomainEventHandler<OrderStockRejectedDomainEvent>, OrderStockRejectedDomainEventHandler>();
        services.AddScoped<IDomainEventHandler<OrderStockReservedDomainEvent>, OrderStockReservedDomainEventHandler>();

        services.AddModuleDatabase<InventoryDbContext>(
            configuration,
            moduleName: "Inventory",
            schemaName: Schemas.Inventory,
            domainAssembly: typeof(StockItem).Assembly);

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

    public static IEndpointRouteBuilder MapInventoryEndpoints(this IEndpointRouteBuilder app)
    {
        GetStockMovementsEndpoint.MapEndpoint(app);
        CancelPurchaseOrderEndpoint.MapEndpoint(app);
        CreatePurchaseOrderEndpoint.MapEndpoint(app);
        GetPurchaseOrdersEndpoint.MapEndpoint(app);
        ReceivePurchaseOrderEndpoint.MapEndpoint(app);
        AdjustStockEndpoint.MapEndpoint(app);
        GetStockByProductEndpoint.MapEndpoint(app);
        GetStockItemsEndpoint.MapEndpoint(app);
        RestockItemEndpoint.MapEndpoint(app);

        return app;
    }
}
