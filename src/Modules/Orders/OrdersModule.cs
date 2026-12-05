using FluentValidation;
using Microsoft.AspNetCore.Routing;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Orbit.Common.Outbox;
using Orbit.Common.Web;
using Orbit.Common;
using Orbit.Modules.Inventory.Contracts;
using Orbit.Modules.Orders.Database;
using Orbit.Modules.Orders.Domain.Customers;
using Orbit.Modules.Orders.Domain.Orders;
using Orbit.Modules.Orders.Features.Customers;
using Orbit.Modules.Orders.Features.Orders;
using Orbit.Modules.Shipments.Contracts;
using Orbit.Modules.Users.Contracts;

namespace Orbit.Modules.Orders;

public static class OrdersModule
{
    public static IServiceCollection AddOrdersModule(
        this IServiceCollection services,
        IConfiguration configuration)
    {
        services.AddScoped<CancelOrderCommandHandler>();
        services.AddScoped<ConfirmOrderStockCommandHandler>();
        services.AddScoped<GetOrderByIdQueryHandler>();
        services.AddScoped<GetOrdersOverviewQueryHandler>();
        services.AddScoped<GetOrdersQueryHandler>();
        services.AddScoped<MarkOrderDeliveredCommandHandler>();
        services.AddScoped<MarkOrderShippedCommandHandler>();
        services.AddScoped<PlaceOrderCommandHandler>();
        services.AddScoped<RejectOrderStockCommandHandler>();
        services.AddScoped<UpsertCustomerCommandHandler>();

        services.AddSingleton<IValidator<CancelOrderCommand>, CancelOrderCommandValidator>();
        services.AddSingleton<IValidator<PlaceOrderCommand>, PlaceOrderCommandValidator>();

        services.AddScoped<IDomainEventHandler<OrderCancelledDomainEvent>, OrderCancelledDomainEventHandler>();
        services.AddScoped<IDomainEventHandler<OrderPlacedDomainEvent>, OrderPlacedDomainEventHandler>();

        services.AddModuleDatabase<OrdersDbContext>(
            configuration,
            moduleName: "Orders",
            schemaName: Schemas.Orders,
            domainAssembly: typeof(Order).Assembly);

        services.AddIdempotentIntegrationEventHandler<
            UserRegisteredIntegrationEvent,
            UserRegisteredIntegrationEventHandler,
            OrdersDbContext>("orders.user-registered");

        services.AddIdempotentIntegrationEventHandler<
            UserProfileUpdatedIntegrationEvent,
            UserProfileUpdatedIntegrationEventHandler,
            OrdersDbContext>("orders.user-profile-updated");

        services.AddIdempotentIntegrationEventHandler<
            OrderStockReservedIntegrationEvent,
            OrderStockReservedIntegrationEventHandler,
            OrdersDbContext>("orders.order-stock-reserved");

        services.AddIdempotentIntegrationEventHandler<
            OrderStockRejectedIntegrationEvent,
            OrderStockRejectedIntegrationEventHandler,
            OrdersDbContext>("orders.order-stock-rejected");

        services.AddIdempotentIntegrationEventHandler<
            ShipmentDispatchedIntegrationEvent,
            ShipmentDispatchedIntegrationEventHandler,
            OrdersDbContext>("orders.shipment-dispatched");

        services.AddIdempotentIntegrationEventHandler<
            ShipmentDeliveredIntegrationEvent,
            ShipmentDeliveredIntegrationEventHandler,
            OrdersDbContext>("orders.shipment-delivered");

        return services;
    }

    public static IEndpointRouteBuilder MapOrdersEndpoints(this IEndpointRouteBuilder app)
    {
        CancelOrderEndpoint.MapEndpoint(app);
        GetOrderByIdEndpoint.MapEndpoint(app);
        GetOrdersEndpoint.MapEndpoint(app);
        GetOrdersOverviewEndpoint.MapEndpoint(app);
        PlaceOrderEndpoint.MapEndpoint(app);

        return app;
    }
}
