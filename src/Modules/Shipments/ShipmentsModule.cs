using FluentValidation;
using Microsoft.AspNetCore.Routing;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Orbit.Common.Outbox;
using Orbit.Common.Web;
using Orbit.Common;
using Orbit.Modules.Inventory.Contracts;
using Orbit.Modules.Orders.Contracts;
using Orbit.Modules.Shipments.Database;
using Orbit.Modules.Shipments.Domain.Shipments;
using Orbit.Modules.Shipments.Features.Shipments;

namespace Orbit.Modules.Shipments;

public static class ShipmentsModule
{
    public static IServiceCollection AddShipmentsModule(
        this IServiceCollection services,
        IConfiguration configuration)
    {
        services.AddScoped<CancelShipmentByOrderCommandHandler>();
        services.AddScoped<ConfirmShipmentDeliveryCommandHandler>();
        services.AddScoped<CreateShipmentForOrderCommandHandler>();
        services.AddScoped<DispatchShipmentCommandHandler>();
        services.AddScoped<GetShipmentByIdQueryHandler>();
        services.AddScoped<GetShipmentsQueryHandler>();
        services.AddScoped<MarkShipmentPackedCommandHandler>();
        services.AddScoped<StartShipmentPickingCommandHandler>();

        services.AddSingleton<IValidator<ConfirmShipmentDeliveryCommand>, ConfirmShipmentDeliveryCommandValidator>();
        services.AddSingleton<IValidator<DispatchShipmentCommand>, DispatchShipmentCommandValidator>();
        services.AddSingleton<IValidator<MarkShipmentPackedCommand>, MarkShipmentPackedCommandValidator>();
        services.AddSingleton<IValidator<StartShipmentPickingCommand>, StartShipmentPickingCommandValidator>();

        services.AddScoped<IDomainEventHandler<ShipmentDeliveredDomainEvent>, ShipmentDeliveredDomainEventHandler>();
        services.AddScoped<IDomainEventHandler<ShipmentDispatchedDomainEvent>, ShipmentDispatchedDomainEventHandler>();

        services.AddModuleDatabase<ShipmentsDbContext>(
            configuration,
            moduleName: "Shipments",
            schemaName: Schemas.Shipments,
            domainAssembly: typeof(Shipment).Assembly);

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

    public static IEndpointRouteBuilder MapShipmentsEndpoints(this IEndpointRouteBuilder app)
    {
        ConfirmShipmentDeliveryEndpoint.MapEndpoint(app);
        DispatchShipmentEndpoint.MapEndpoint(app);
        GetShipmentByIdEndpoint.MapEndpoint(app);
        GetShipmentsEndpoint.MapEndpoint(app);
        MarkShipmentPackedEndpoint.MapEndpoint(app);
        StartShipmentPickingEndpoint.MapEndpoint(app);

        return app;
    }
}
