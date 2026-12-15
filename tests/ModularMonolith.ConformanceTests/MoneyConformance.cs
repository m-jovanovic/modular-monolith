using System.Net;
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
    private static async Task VerifyMoneyAsync(string runtime, Uri baseUri, HttpClient anonClient, NpgsqlConnection db)
    {
        CategoryDto[] categories = (await anonClient.GetFromJsonAsync<CategoryDto[]>("/api/catalog/categories"))!;
        using HttpClient admin = await CreateAuthenticatedClientAsync(baseUri, "admin@example.com", "Demo!Admin123");

        using HttpResponseMessage created = await admin.PostAsJsonAsync("/api/catalog/products", new
        {
            categoryId = categories[0].Id,
            sku = $"MONEY-{Guid.NewGuid():N}"[..20],
            name = "Banker's Rounding Probe",
            description = "Exact decimal money conformance SKU",
            unitPrice = 12.345m,
            currency = "USD",
            weightGrams = 100,
            publishImmediately = true
        });
        Assert.Equal(HttpStatusCode.Created, created.StatusCode);
        Guid productId = (await created.Content.ReadFromJsonAsync<CreatedProductDto>())!.ProductId;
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

        using HttpClient buyer = await CreateAuthenticatedClientAsync(baseUri, "buyer@example.com", "Demo!Buyer123");
        using HttpResponseMessage placed = await buyer.PostAsJsonAsync("/api/orders", new
        {
            recipientName = "Money Probe",
            shippingStreet = "1 Decimal Way",
            shippingCity = "Austin",
            shippingCountry = "USA",
            shippingPostalCode = "78701",
            items = new[] { new { productId, quantity = 3 } }
        });
        Assert.Equal(HttpStatusCode.Created, placed.StatusCode);
        Guid orderId = (await placed.Content.ReadFromJsonAsync<CreatedOrderDto>())!.OrderId;

        OrderDto order = (await buyer.GetFromJsonAsync<OrderDto>($"/api/orders/{orderId}"))!;
        (decimal total, decimal unit, decimal line) = await db.QuerySingleAsync<(decimal, decimal, decimal)>("""
            SELECT o.total_amount, i.unit_price, i.line_total
            FROM orders.orders o JOIN orders.order_items i ON i.order_id = o.id
            WHERE o.id = @orderId;
            """, new { orderId });
        Assert.True(order.TotalAmount == 8.04m && total == 8.04m && unit == 2.68m && line == 8.04m,
            $"[{runtime}] 3 x 2.68: API total {order.TotalAmount}, stored total {total}, unit {unit}, line {line}; expected 8.04 / 2.68 / 8.04.");

        // A price that fits numeric(18,2) can still give a line total that does not: the order is refused, never a 500.
        using HttpResponseMessage huge = await admin.PostAsJsonAsync("/api/catalog/products", new
        {
            categoryId = categories[0].Id,
            sku = $"HUGE-{Guid.NewGuid():N}"[..20],
            name = "Overflow Probe",
            description = "Order total range conformance SKU",
            unitPrice = 5_000_000_000_000_000m,
            currency = "USD",
            weightGrams = 100,
            publishImmediately = true
        });
        Assert.Equal(HttpStatusCode.Created, huge.StatusCode);
        Guid hugeId = (await huge.Content.ReadFromJsonAsync<CreatedProductDto>())!.ProductId;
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
        await VerifyRevenuePerCurrencyAsync(runtime, baseUri, anonClient, db, admin, categories[0].Id);
    }

    /// <summary>
    /// The overview never adds amounts in different currencies: a new customer confirms two USD 10 orders and one
    /// EUR 10 order, and sees USD 20 and EUR 10.
    /// </summary>
    private static async Task VerifyRevenuePerCurrencyAsync(
        string runtime, Uri baseUri, HttpClient anonClient, NpgsqlConnection db, HttpClient admin, Guid categoryId)
    {
        string email = $"revenue-{Guid.NewGuid():N}"[..20] + "@example.com";
        using (HttpResponseMessage registered = await anonClient.PostAsJsonAsync("/api/users/register",
            new { email, password = "Demo!Revenue123", firstName = "Revenue", lastName = "Probe" }))
        {
            Assert.Equal(HttpStatusCode.Created, registered.StatusCode);
        }

        async Task<Guid> ProductAsync(string currency)
        {
            using HttpResponseMessage created = await admin.PostAsJsonAsync("/api/catalog/products", new
            {
                categoryId,
                sku = $"FX-{currency}-{Guid.NewGuid():N}"[..20],
                name = $"Currency Probe {currency}",
                description = "Revenue per currency conformance SKU",
                unitPrice = 10m,
                currency,
                weightGrams = 100,
                publishImmediately = true
            });
            Assert.Equal(HttpStatusCode.Created, created.StatusCode);
            return (await created.Content.ReadFromJsonAsync<CreatedProductDto>())!.ProductId;
        }

        Guid usd = await ProductAsync("USD");
        Guid eur = await ProductAsync("EUR");
        await WaitForOutboxAndBusIdleAsync(anonClient, db);
        await StockProductAsync(admin, usd, 10, 1);
        await StockProductAsync(admin, eur, 10, 1);

        using HttpClient customer = await CreateAuthenticatedClientAsync(baseUri, email, "Demo!Revenue123");
        foreach (Guid productId in new[] { usd, usd, eur })
        {
            using HttpResponseMessage placed = await customer.PostAsJsonAsync("/api/orders", new
            {
                recipientName = "Revenue Probe",
                shippingStreet = "1 Ledger Way",
                shippingCity = "Austin",
                shippingCountry = "USA",
                shippingPostalCode = "78701",
                items = new[] { new { productId, quantity = 1 } }
            });
            Assert.Equal(HttpStatusCode.Created, placed.StatusCode);
        }

        await WaitForOutboxAndBusIdleAsync(anonClient, db);
        OrdersOverviewDto overview = (await customer.GetFromJsonAsync<OrdersOverviewDto>("/api/orders/overview"))!;
        Assert.Equal(3, overview.ConfirmedCount);
        string revenue = string.Join(", ", overview.ConfirmedRevenueByCurrency.Select(r => $"{r.Currency} {r.Amount:0.00}"));
        Assert.True(revenue == "EUR 10.00, USD 20.00",
            $"[{runtime}] Confirmed revenue must be grouped by currency and sorted by it: expected [EUR 10.00, USD 20.00], got [{revenue}].");
    }
}
