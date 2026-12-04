using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Orbit.Common.Infrastructure;
using Orbit.Common.Infrastructure.Pipeline;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Modules.Inventory.IntegrationEvents;
using Orbit.Modules.Orders.Application.Customers.UpdateCustomerProfile;
using Orbit.Modules.Orders.Application.Customers.UpsertCustomer;
using Orbit.Modules.Orders.Application.Orders.ConfirmOrderStock;
using Orbit.Modules.Orders.Application.Orders.MarkOrderDelivered;
using Orbit.Modules.Orders.Application.Orders.MarkOrderShipped;
using Orbit.Modules.Orders.Application.Orders.RejectOrderStock;
using Orbit.Modules.Orders.Domain.Abstractions;
using Orbit.Modules.Orders.Domain.Customers;
using Orbit.Modules.Orders.Domain.Orders;
using Orbit.Modules.Orders.Infrastructure.Customers;
using Orbit.Modules.Orders.Infrastructure.Orders;
using Orbit.Modules.Shipments.IntegrationEvents;
using Orbit.Modules.Users.IntegrationEvents;

namespace Orbit.Modules.Orders.Infrastructure;

public static class OrdersModule
{
    public static IServiceCollection AddOrdersModule(
        this IServiceCollection services,
        IConfiguration configuration)
    {
        services.AddModuleApplication(Application.AssemblyReference.Assembly);
        services.AddEndpoints(Presentation.AssemblyReference.Assembly);

        services.AddModuleDatabase<OrdersDbContext>(
            configuration,
            moduleName: "Orders",
            schemaName: Schemas.Orders,
            domainAssembly: typeof(Order).Assembly);

        services.AddScoped<ICustomerRepository, CustomerRepository>();
        services.AddScoped<IOrderRepository, OrderRepository>();
        services.AddScoped<IOrdersUnitOfWork>(sp => sp.GetRequiredService<OrdersDbContext>());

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
}
