using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Mvc.Testing;
using Microsoft.Extensions.DependencyInjection;
using ModularMonolith.Common.Database;
using ModularMonolith.Common.Domain;
using ModularMonolith.Modules.Catalog.Contracts;
using ModularMonolith.Modules.Inventory;
using ModularMonolith.Modules.Inventory.Database;
using ModularMonolith.Modules.Inventory.Features.Reservations;
using ModularMonolith.Modules.Inventory.Features.Stock;
using ModularMonolith.Modules.Orders.Contracts;
using Xunit;

namespace ModularMonolith.IntegrationTests;

/// <summary>
/// Orders reserved in one transaction see each other's reservations, exactly as if they had been reserved one
/// after the other.
/// </summary>
public sealed class GroupedReservationTests(ModularMonolithWebAppFactory factory) : IClassFixture<ModularMonolithWebAppFactory>
{
    [Fact]
    public async Task OrdersOfOneGroup_ShareTheStock_AndEachOrderIsDecidedOnce()
    {
        await using WebApplicationFactory<Program> app =
            factory.WithWebHostBuilder(builder => builder.UseSetting("Database:SeedDemoData", "false"));
        app.Services.EnableDemoOpeningStock();
        await using AsyncServiceScope scope = app.Services.CreateAsyncScope();
        DbSession session = scope.ServiceProvider.GetRequiredService<DbSession>();

        // The opening stock of this SKU is 18.
        Guid productId = Guid.NewGuid();
        await scope.ServiceProvider.GetRequiredService<ProductPublishedIntegrationEventHandler>()
            .Handle(new ProductPublishedIntegrationEvent(
                Guid.NewGuid(), DateTime.UtcNow, productId, "SRV-BLADE-X2", "Blade", 10m, "USD"));

        OrderPlacedIntegrationEvent first = OrderPlaced(productId, 10);
        OrderPlacedIntegrationEvent tooLarge = OrderPlaced(productId, 9);
        OrderPlacedIntegrationEvent last = OrderPlaced(productId, 8);
        OrderPlacedIntegrationEvent cancelled = OrderPlaced(productId, 1);
        OrderPlacedIntegrationEvent[] group = [first, tooLarge, cancelled, first with { Id = Guid.NewGuid() }, last];
        OrderPlacedIntegrationEventHandler handler =
            scope.ServiceProvider.GetRequiredService<OrderPlacedIntegrationEventHandler>();

        // Rolled back at the end, so the orders module never hears about orders it does not have.
        await session.InTransactionAsync(
            async () =>
            {
                await scope.ServiceProvider.GetRequiredService<InventoryDb>()
                    .RecordCancellationAsync(cancelled.OrderId, CancellationToken.None);

                await handler.LockAsync(group, CancellationToken.None);
                foreach (OrderPlacedIntegrationEvent orderPlaced in group)
                {
                    await handler.Handle(orderPlaced);
                }

                Assert.Equal(18, await session.ExecuteScalarAsync<int>(
                    "SELECT quantity_reserved FROM inventory.stock_items WHERE product_id = @productId",
                    new { productId },
                    CancellationToken.None));
                // The opening stock, and one movement for each of the two orders that got theirs.
                Assert.Equal(3, await session.ExecuteScalarAsync<int>(
                    "SELECT COUNT(*)::int FROM inventory.stock_movements WHERE product_id = @productId",
                    new { productId },
                    CancellationToken.None));

                Assert.Equal("Reserved", await StatusAsync(session, first));
                Assert.Equal("Rejected", await StatusAsync(session, tooLarge));
                Assert.Equal("Reserved", await StatusAsync(session, last));
                Assert.Null(await StatusAsync(session, cancelled));
                return Result.Failure(new Error("Test.RollBack", "Nothing of this test is kept.", ErrorType.Problem));
            },
            CancellationToken.None);
    }

    private static Task<string?> StatusAsync(DbSession session, OrderPlacedIntegrationEvent orderPlaced) =>
        session.QuerySingleOrDefaultAsync<string>(
            "SELECT status FROM inventory.stock_reservations WHERE order_id = @OrderId",
            new { orderPlaced.OrderId },
            CancellationToken.None);

    private static OrderPlacedIntegrationEvent OrderPlaced(Guid productId, int quantity)
    {
        Guid orderId = Guid.NewGuid();
        return new OrderPlacedIntegrationEvent(
            Guid.NewGuid(), DateTime.UtcNow, orderId, $"ORD-{orderId:N}"[..20], Guid.NewGuid(), "Ada", "ada@example.test",
            "1 Street", "City", "US", "10001",
            [new OrderLineItemContract(productId, "SRV-BLADE-X2", "Blade", quantity, 10m)]);
    }
}
