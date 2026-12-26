using System.Globalization;
using System.Net;
using System.Text.Json;
using Dapper;
using Npgsql;
using Xunit;

namespace ModularMonolith.ConformanceTests;

public sealed partial class PolyglotRuntimeConformanceTests
{
    /// <summary>
    /// Spec §5.1: money is a decimal rounded to 2 places half to even, never binary floating point.
    /// The amounts are chosen so that half-up rounding or float arithmetic gives a different answer:
    /// 12.345 -> 12.34 (half-up: 12.35), 0.125 -> 0.12 (float half-up: 0.13), 2.675 -> 2.68 (float: 2.67),
    /// and 3 x 2.68 = 8.04 (float: 8.040000000000001).
    /// </summary>
    private static async Task VerifyMoneyAsync(string runtime, SeededUsers seeded, HttpClient anonClient, NpgsqlConnection db)
    {
        CategoryDto[] categories = (await anonClient.GetFromJsonAsync<CategoryDto[]>("/api/catalog/categories"))!;
        HttpClient admin = await seeded.AdminAsync();

        Guid productId = await CreateProductAsync(admin, categories[0].Id, "MONEY", 12.345m);
        await WaitForOutboxAndBusIdleAsync(anonClient, db);
        await StockProductAsync(admin, productId, 10, 1);

        async Task ExpectPriceAsync(decimal expected, string step)
        {
            ProductDto product = (await anonClient.GetFromJsonAsync<ProductDto>($"/api/catalog/products/{productId}"))!;
            decimal stored = await db.ExecuteScalarAsync<decimal>(
                "SELECT unit_price FROM catalog.products WHERE id = @productId;", new { productId });
            Assert.True(product.UnitPrice == expected && stored == expected,
                $"[{runtime}] {step}: expected {expected}, API returned {product.UnitPrice}, catalog.products holds {stored}.");
        }

        await ExpectPriceAsync(12.34m, "create with 12.345");

        // A product created without a currency is priced in USD.
        using (HttpResponseMessage draft = await admin.PostAsJsonAsync("/api/catalog/products", new
        {
            categoryId = categories[0].Id,
            sku = $"NOCUR-{Guid.NewGuid():N}"[..20],
            name = "Default Currency Probe",
            unitPrice = 1m,
            weightGrams = 100,
            publishImmediately = false
        }))
        {
            Assert.Equal(HttpStatusCode.Created, draft.StatusCode);
            Guid draftId = (await draft.Content.ReadFromJsonAsync<CreatedProductDto>())!.ProductId;
            JsonElement stored = await GetJsonAsync(runtime, anonClient, $"/api/catalog/products/{draftId}");
            Assert.Equal("USD", stored.GetProperty("currency").GetString());
        }

        foreach ((decimal input, decimal expected) in new[] { (0.125m, 0.12m), (2.675m, 2.68m) })
        {
            using HttpResponseMessage priced = await admin.PutAsJsonAsync(
                $"/api/catalog/products/{productId}/price", new { unitPrice = input });
            Assert.Equal(HttpStatusCode.NoContent, priced.StatusCode);
            await ExpectPriceAsync(expected, $"price update to {input}");
        }

        // The JSON number is read exactly, never through a binary double: 12.3450000000000001 lies just above the
        // midpoint and rounds up, and 90071992547409.93 has more digits than a double keeps.
        foreach ((string raw, decimal expected) in new[] { ("12.3450000000000001", 12.35m), ("90071992547409.93", 90071992547409.93m) })
        {
            using StringContent body = new($"{{\"unitPrice\":{raw}}}", System.Text.Encoding.UTF8, "application/json");
            using HttpResponseMessage priced = await admin.PutAsync($"/api/catalog/products/{productId}/price", body);
            Assert.Equal(HttpStatusCode.NoContent, priced.StatusCode);
            await ExpectPriceAsync(expected, $"price update to the raw JSON number {raw}");
        }

        using (HttpResponseMessage restored = await admin.PutAsJsonAsync($"/api/catalog/products/{productId}/price", new { unitPrice = 2.68m }))
        {
            Assert.Equal(HttpStatusCode.NoContent, restored.StatusCode);
        }

        await WaitForOutboxAndBusIdleAsync(anonClient, db);

        HttpClient buyer = await seeded.BuyerAsync();
        Guid orderId = await PlaceOrderAsync(buyer, productId, 3);

        OrderDto order = (await buyer.GetFromJsonAsync<OrderDto>($"/api/orders/{orderId}"))!;
        (decimal total, decimal unit, decimal line) = await db.QuerySingleAsync<(decimal, decimal, decimal)>("""
            SELECT o.total_amount, i.unit_price, i.line_total
            FROM orders.orders o JOIN orders.order_items i ON i.order_id = o.id
            WHERE o.id = @orderId;
            """, new { orderId });
        Assert.True(order.TotalAmount == 8.04m && total == 8.04m && unit == 2.68m && line == 8.04m,
            $"[{runtime}] 3 x 2.68: API total {order.TotalAmount}, stored total {total}, unit {unit}, line {line}; expected 8.04 / 2.68 / 8.04.");

        // A price that fits numeric(18,2) can still give a line total that does not: the order is refused, never a 500.
        Guid hugeId = await CreateProductAsync(admin, categories[0].Id, "HUGE", 5_000_000_000_000_000m);
        await WaitForOutboxAndBusIdleAsync(anonClient, db);
        using (HttpResponseMessage overflow = await buyer.PostAsJsonAsync("/api/orders", new
        {
            recipientName = "Money Probe",
            shippingStreet = "1 Decimal Way",
            shippingCity = "Austin",
            shippingCountry = "USA",
            shippingPostalCode = "78701",
            items = new[] { new { productId = hugeId, quantity = 2 } }
        }))
        {
            Assert.Equal("400 Orders.AmountTooLarge", await OutcomeAsync(overflow));
        }

        await WaitForOutboxAndBusIdleAsync(anonClient, db);
        await VerifyRevenuePerCurrencyAsync(anonClient.BaseAddress!, anonClient, db, admin, categories[0].Id);
    }

    /// <summary>
    /// The overview never adds amounts in different currencies: a new customer confirms two USD 10 orders and one
    /// EUR 10 order, and sees USD 20 and EUR 10.
    /// </summary>
    private static async Task VerifyRevenuePerCurrencyAsync(
        Uri baseUri, HttpClient anonClient, NpgsqlConnection db, HttpClient admin, Guid categoryId)
    {
        string email = $"revenue-{Guid.NewGuid():N}"[..20] + "@example.com";
        using (HttpResponseMessage registered = await anonClient.PostAsJsonAsync("/api/users/register",
            new { email, password = "Demo!Revenue123", firstName = "Revenue", lastName = "Probe" }))
        {
            Assert.Equal(HttpStatusCode.Created, registered.StatusCode);
        }

        Guid usd = await CreateProductAsync(admin, categoryId, "FX-USD", 10m);
        Guid eur = await CreateProductAsync(admin, categoryId, "FX-EUR", 10m, "EUR");
        await WaitForOutboxAndBusIdleAsync(anonClient, db);
        await StockProductAsync(admin, usd, 10, 1);
        await StockProductAsync(admin, eur, 10, 1);

        using HttpClient customer = await CreateAuthenticatedClientAsync(baseUri, email, "Demo!Revenue123");
        foreach (Guid productId in new[] { usd, usd, eur })
        {
            await PlaceOrderAsync(customer, productId, 1);
        }

        await WaitForOutboxAndBusIdleAsync(anonClient, db);
        OrdersOverviewDto overview = (await customer.GetFromJsonAsync<OrdersOverviewDto>("/api/orders/overview"))!;
        Assert.Equal(3, overview.ConfirmedCount);
        // A runner with a decimal comma must check the same ordered, numeric totals.
        CultureInfo previous = CultureInfo.CurrentCulture;
        try
        {
            CultureInfo.CurrentCulture = CultureInfo.GetCultureInfo("de-DE");
            CurrencyAmountDto[] expected = [new("EUR", 10m), new("USD", 20m)];
            Assert.Equal(expected, overview.ConfirmedRevenueByCurrency);
        }
        finally
        {
            CultureInfo.CurrentCulture = previous;
        }
    }

    private static async Task<Guid> CreateProductAsync(
        HttpClient catalogClient, Guid categoryId, string skuPrefix, decimal unitPrice, string currency = "USD")
    {
        CreatedProductDto product = await PublishProductAsync(catalogClient, new(
            categoryId, $"{skuPrefix}-{Guid.NewGuid():N}"[..20], $"{skuPrefix} Probe", "Conformance SKU", unitPrice, 100, currency));
        return product.ProductId;
    }

    private static async Task<CreatedProductDto> PublishProductAsync(HttpClient client, PublishedProduct product)
    {
        using HttpResponseMessage created = await client.PostAsJsonAsync("/api/catalog/products", product);
        Assert.Equal(HttpStatusCode.Created, created.StatusCode);
        return (await created.Content.ReadFromJsonAsync<CreatedProductDto>())!;
    }

    private static async Task<Guid> PlaceOrderAsync(HttpClient customer, Guid productId, int quantity)
    {
        using HttpResponseMessage placed = await customer.PostAsJsonAsync("/api/orders", new
        {
            recipientName = "Conformance Dock",
            shippingStreet = "1 Conformance Way",
            shippingCity = "Austin",
            shippingCountry = "USA",
            shippingPostalCode = "78701",
            items = new[] { new { productId, quantity } }
        });
        Assert.Equal(HttpStatusCode.Created, placed.StatusCode);
        return (await placed.Content.ReadFromJsonAsync<CreatedOrderDto>())!.OrderId;
    }
}
