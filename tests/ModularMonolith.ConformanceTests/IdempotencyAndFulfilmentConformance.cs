using System.Net;
using System.Net.Http.Json;
using System.Text.Json;
using Dapper;
using Npgsql;
using Xunit;

namespace ModularMonolith.ConformanceTests;

/// <summary>
/// A retried order placement with the same Idempotency-Key returns the first order instead of placing another, and
/// once the warehouse starts picking an order the customer can no longer cancel it.
/// </summary>
public sealed partial class PolyglotRuntimeConformanceTests
{
    private static async Task VerifyIdempotentOrdersAndFulfilmentLockAsync(
        string runtime,
        SeededUsers seeded,
        HttpClient anonClient,
        NpgsqlConnection db)
    {
        HttpClient admin = await seeded.AdminAsync();
        HttpClient buyer = await seeded.BuyerAsync();
        HttpClient warehouse = await seeded.WarehouseAsync();

        CategoryDto[] categories = (await anonClient.GetFromJsonAsync<CategoryDto[]>("/api/catalog/categories"))!;
        Guid productId = await CreateProductAsync(admin, categories[0].Id, "IDEM", 80.00m);
        await WaitForOutboxAndBusIdleAsync(anonClient, db);
        await StockProductAsync(admin, productId, 10, 1);

        var body = new
        {
            recipientName = "Retry Dock",
            shippingStreet = "1 Retry Rd",
            shippingCity = "Austin",
            shippingCountry = "USA",
            shippingPostalCode = "78701",
            items = new[] { new { productId, quantity = 2 } }
        };
        string key = $"checkout-{Guid.NewGuid():N}";

        async Task<HttpResponseMessage> PlaceAsync(HttpClient client, string idempotencyKey)
        {
            using HttpRequestMessage request = new(HttpMethod.Post, "/api/orders") { Content = JsonContent.Create(body) };
            request.Headers.TryAddWithoutValidation("Idempotency-Key", idempotencyKey);
            return await client.SendAsync(request);
        }

        HttpResponseMessage[] retries = await Task.WhenAll(Enumerable.Range(0, 3).Select(_ => PlaceAsync(buyer, key)));
        Guid[] orderIds = await Task.WhenAll(retries.Select(async r =>
        {
            Assert.Equal(HttpStatusCode.Created, r.StatusCode);
            return (await r.Content.ReadFromJsonAsync<CreatedOrderDto>())!.OrderId;
        }));
        foreach (HttpResponseMessage r in retries)
        {
            r.Dispose();
        }

        Guid orderId = orderIds[0];
        Assert.True(orderIds.All(id => id == orderId),
            $"[{runtime}] Concurrent retries with one Idempotency-Key must return one order, got [{string.Join(", ", orderIds)}].");
        using (HttpResponseMessage replay = await PlaceAsync(buyer, key))
        {
            Assert.Equal(HttpStatusCode.Created, replay.StatusCode);
            Assert.Equal(orderId, (await replay.Content.ReadFromJsonAsync<CreatedOrderDto>())!.OrderId);
        }

        // Keys are scoped to the customer: another customer's identical key places its own order.
        Guid otherOrderId;
        using (HttpResponseMessage otherCustomer = await PlaceAsync(admin, key))
        {
            Assert.Equal(HttpStatusCode.Created, otherCustomer.StatusCode);
            otherOrderId = (await otherCustomer.Content.ReadFromJsonAsync<CreatedOrderDto>())!.OrderId;
            Assert.NotEqual(orderId, otherOrderId);
        }

        using (HttpResponseMessage tooLong = await PlaceAsync(buyer, new string('k', 101)))
        {
            Assert.Equal(HttpStatusCode.BadRequest, tooLong.StatusCode);
            using JsonDocument problem = JsonDocument.Parse(await tooLong.Content.ReadAsStringAsync());
            Assert.Contains(problem.RootElement.GetProperty("errors").EnumerateArray(),
                e => e.GetProperty("code").GetString() == "IdempotencyKey.MaxLength");
        }

        await WaitForOutboxAndBusIdleAsync(anonClient, db);
        Guid buyerId = (await GetJsonAsync(runtime, buyer, "/api/users/me")).GetProperty("id").GetGuid();
        Guid adminId = (await GetJsonAsync(runtime, admin, "/api/users/me")).GetProperty("id").GetGuid();
        var orders = (await db.QueryAsync<(Guid CustomerId, Guid OrderId)>(
            "SELECT customer_id, id FROM orders.orders WHERE idempotency_key = @key", new { key })).ToArray();
        Assert.Equal(2, orders.Length);
        Assert.Contains((buyerId, orderId), orders);
        Assert.Contains((adminId, otherOrderId), orders);

        // Picking starts: the order is told, and cancelling is refused from then on.
        ShipmentDto shipment = Assert.Single(await ListShipmentsAsync(warehouse), s => s.OrderId == orderId);
        Assert.Equal(HttpStatusCode.NoContent,
            (await warehouse.PostAsync($"/api/shipments/{shipment.Id}/start-picking", null)).StatusCode);
        await WaitForOutboxAndBusIdleAsync(anonClient, db);

        using (HttpResponseMessage refused = await buyer.PostAsJsonAsync($"/api/orders/{orderId}/cancel", new { reason = "Too late" }))
        {
            Assert.Equal("409 Orders.FulfilmentStarted", await OutcomeAsync(refused));
        }

        OrderDto order = (await buyer.GetFromJsonAsync<OrderDto>($"/api/orders/{orderId}"))!;
        Assert.Equal("Confirmed", order.Status);
        StockItemDto stock = (await anonClient.GetFromJsonAsync<StockItemDto>($"/api/inventory/stock/{productId}"))!;
        Assert.Equal(10, stock.QuantityOnHand);
        Assert.Equal(4, stock.QuantityReserved);
    }

    private static async Task<ShipmentDto[]> ListShipmentsAsync(HttpClient client) =>
        (await client.GetFromJsonAsync<PagedDto<ShipmentDto>>("/api/shipments?pageSize=100"))!.Items;
}
