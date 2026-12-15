using System.Net;
using System.Net.Http.Json;
using Dapper;
using Npgsql;
using Xunit;

namespace ModularMonolith.ConformanceTests;

/// <summary>
/// A cancellation that races the warehouse: the order is picked, packed and dispatched while Orders has not yet heard
/// about it, so Orders still lets the customer cancel. Shipments decides: it refuses the cancellation, Inventory keeps
/// the stock reserved, and once the delayed shipment events arrive the order goes ahead as Shipped. The units are
/// never released and sold a second time.
/// </summary>
public sealed partial class PolyglotRuntimeConformanceTests
{
    private const string HoldShipmentsOutboxSql =
        """
        CREATE OR REPLACE FUNCTION shipments.conformance_hold_outbox() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            NEW.next_attempt_on_utc := now() + interval '1 day';
            RETURN NEW;
        END $$;
        CREATE TRIGGER conformance_hold_outbox BEFORE INSERT ON shipments.outbox_messages
            FOR EACH ROW EXECUTE FUNCTION shipments.conformance_hold_outbox();
        """;

    private const string ReleaseShipmentsOutboxSql =
        """
        DROP TRIGGER IF EXISTS conformance_hold_outbox ON shipments.outbox_messages;
        DROP FUNCTION IF EXISTS shipments.conformance_hold_outbox();
        UPDATE shipments.outbox_messages SET next_attempt_on_utc = now() WHERE processed_on_utc IS NULL;
        """;

    private static async Task VerifyCancellationRacingFulfilmentAsync(
        string runtime,
        Uri baseUri,
        HttpClient anonClient,
        NpgsqlConnection db)
    {
        using HttpClient admin = await CreateAuthenticatedClientAsync(baseUri, "admin@example.com", "Demo!Admin123");
        using HttpClient buyer = await CreateAuthenticatedClientAsync(baseUri, "buyer@example.com", "Demo!Buyer123");
        using HttpClient warehouse = await CreateAuthenticatedClientAsync(baseUri, "warehouse@example.com", "Demo!Warehouse123");

        CategoryDto[] categories = (await anonClient.GetFromJsonAsync<CategoryDto[]>("/api/catalog/categories"))!;
        using HttpResponseMessage created = await admin.PostAsJsonAsync("/api/catalog/products", new
        {
            categoryId = categories[0].Id,
            sku = $"RACE-{Guid.NewGuid().ToString("N")[..6].ToUpperInvariant()}",
            name = "Contended Fibre Tray",
            description = "Cancellation racing fulfilment conformance SKU",
            unitPrice = 40.00m,
            currency = "USD",
            weightGrams = 500,
            publishImmediately = true
        });
        Assert.Equal(HttpStatusCode.Created, created.StatusCode);
        Guid productId = (await created.Content.ReadFromJsonAsync<CreatedProductDto>())!.ProductId;
        await WaitForOutboxAndBusIdleAsync(anonClient, db);
        await StockProductAsync(admin, productId, 10, 1);

        async Task<Guid> PlaceAsync(int quantity)
        {
            using HttpResponseMessage placed = await buyer.PostAsJsonAsync("/api/orders", new
            {
                recipientName = "Race Dock",
                shippingStreet = "1 Race Rd",
                shippingCity = "Austin",
                shippingCountry = "USA",
                shippingPostalCode = "78701",
                items = new[] { new { productId, quantity } }
            });
            Assert.Equal(HttpStatusCode.Created, placed.StatusCode);
            return (await placed.Content.ReadFromJsonAsync<CreatedOrderDto>())!.OrderId;
        }

        Guid orderId = await PlaceAsync(1);
        await WaitForOutboxAndBusIdleAsync(anonClient, db);
        ShipmentDto shipment = Assert.Single(await ListShipmentsAsync(warehouse), s => s.OrderId == orderId);

        // Orders hears nothing from the warehouse while the shipment's events are held back.
        await db.ExecuteAsync(HoldShipmentsOutboxSql);
        try
        {
            Assert.Equal(HttpStatusCode.NoContent, (await warehouse.PostAsync($"/api/shipments/{shipment.Id}/start-picking", null)).StatusCode);
            Assert.Equal(HttpStatusCode.NoContent, (await warehouse.PostAsync($"/api/shipments/{shipment.Id}/pack", null)).StatusCode);
            Assert.Equal(HttpStatusCode.NoContent, (await warehouse.PostAsJsonAsync(
                $"/api/shipments/{shipment.Id}/dispatch", new { carrier = "DHL", trackingCode = (string?)null })).StatusCode);
            using (HttpResponseMessage cancel = await buyer.PostAsJsonAsync($"/api/orders/{orderId}/cancel", new { reason = "Raced the warehouse" }))
            {
                Assert.Equal(HttpStatusCode.NoContent, cancel.StatusCode);
            }

            await WaitForOutboxAndBusIdleAsync(anonClient, db, heldShipments: true);

            OrderDto pending = (await buyer.GetFromJsonAsync<OrderDto>($"/api/orders/{orderId}"))!;
            Assert.True(pending.Status == "CancellationPending",
                $"[{runtime}] An order whose cancellation Shipments has not accepted must stay CancellationPending, got {pending.Status}.");
            StockItemDto held = (await anonClient.GetFromJsonAsync<StockItemDto>($"/api/inventory/stock/{productId}"))!;
            Assert.True(held.QuantityReserved == 1 && held.AvailableQuantity == 9,
                $"[{runtime}] A refused cancellation must not release stock: reserved {held.QuantityReserved}, available {held.AvailableQuantity}; expected 1 and 9.");
            Assert.False(await db.ExecuteScalarAsync<bool>(
                "SELECT EXISTS (SELECT 1 FROM inventory.cancelled_orders WHERE order_id = @orderId)", new { orderId }));
        }
        finally
        {
            await db.ExecuteAsync(ReleaseShipmentsOutboxSql);
        }

        await WaitForOutboxAndBusIdleAsync(anonClient, db);

        OrderDto shipped = (await buyer.GetFromJsonAsync<OrderDto>($"/api/orders/{orderId}"))!;
        Assert.True(shipped.Status == "Shipped", $"[{runtime}] The dispatched order must end Shipped, got {shipped.Status}.");
        Assert.Equal("Dispatched", (await warehouse.GetFromJsonAsync<ShipmentDto>($"/api/shipments/{shipment.Id}"))!.Status);
        StockItemDto stock = (await anonClient.GetFromJsonAsync<StockItemDto>($"/api/inventory/stock/{productId}"))!;
        Assert.True(stock is { QuantityOnHand: 9, QuantityReserved: 0, AvailableQuantity: 9 },
            $"[{runtime}] After dispatch: on hand {stock.QuantityOnHand}, reserved {stock.QuantityReserved}, available {stock.AvailableQuantity}; expected 9, 0, 9.");

        // The 9 remaining units can be sold, and no more.
        Guid resale = await PlaceAsync(10);
        await WaitForOutboxAndBusIdleAsync(anonClient, db);
        Assert.Equal("StockRejected", (await buyer.GetFromJsonAsync<OrderDto>($"/api/orders/{resale}"))!.Status);
        stock = (await anonClient.GetFromJsonAsync<StockItemDto>($"/api/inventory/stock/{productId}"))!;
        Assert.True(stock.AvailableQuantity == 9, $"[{runtime}] Available stock must stay 9, got {stock.AvailableQuantity}.");
    }
}
