using System.Net.Http.Headers;
using System.Text.Json;
using Dapper;
using Npgsql;
using Xunit;

namespace ModularMonolith.ConformanceTests;

/// <summary>
/// The search of the order, shipment, stock, purchase order and user lists, and the inventory totals: what a
/// console needs from every row of a list without reading every page of it.
/// </summary>
public sealed partial class PolyglotRuntimeConformanceTests
{
    private static readonly string[] InventoryOverviewFields =
        ["quantityOnHand", "quantityReserved", "availableQuantity", "outstandingPurchaseOrderCount", "quantityOnOrder"];

    private static async Task VerifySearchAndInventoryOverviewAsync(string runtime, Uri baseUri, HttpClient anonClient, NpgsqlConnection db)
    {
        using HttpClient admin = await CreateAuthenticatedClientAsync(baseUri, "admin@example.com", "Demo!Admin123");
        using HttpClient buyer = await CreateAuthenticatedClientAsync(baseUri, "buyer@example.com", "Demo!Buyer123");
        using HttpClient warehouse = await CreateAuthenticatedClientAsync(baseUri, "warehouse@example.com", "Demo!Warehouse123");
        Guid buyerId = Guid.Parse((await GetJsonAsync(runtime, buyer, "/api/users/me")).GetProperty("id").GetString()!);

        // Five rows of the buyer and three of another customer, that one name finds.
        string tag = $"Find{Guid.NewGuid().ToString("N")[..8]}";
        object rows = new { tag, buyerId, strangerId = Guid.NewGuid() };
        await db.ExecuteAsync(
            """
            INSERT INTO orders.orders (id, order_number, customer_id, customer_name, customer_email, shipping_street, shipping_city,
                shipping_country, shipping_postal_code, currency, total_amount, status, created_at_utc, updated_at_utc)
            SELECT gen_random_uuid(), 'ORD-' || upper(@tag) || '-' || g, CASE WHEN g <= 5 THEN @buyerId ELSE @strangerId END, @tag || ' Person',
                   'mail' || g || '@' || lower(@tag) || '.test', 'Street 1', 'City', 'US', '1', 'USD', 1.00,
                   CASE WHEN g = 1 THEN 'Cancelled' ELSE 'StockRejected' END, now() - g * interval '1 minute', now()
            FROM generate_series(1, 8) AS g;

            INSERT INTO shipments.shipments (id, shipment_number, order_id, customer_id, order_number, recipient_name, shipping_street,
                shipping_city, shipping_country, shipping_postal_code, status, created_at_utc, updated_at_utc)
            SELECT gen_random_uuid(), 'SHP-' || upper(@tag) || '-' || g, gen_random_uuid(), CASE WHEN g <= 5 THEN @buyerId ELSE @strangerId END,
                   'ORD-' || upper(@tag) || '-' || g, @tag || ' Person', 'Street 1', 'City', 'US', '1',
                   CASE WHEN g = 1 THEN 'Cancelled' ELSE 'Delivered' END, now() - g * interval '1 minute', now()
            FROM generate_series(1, 8) AS g;
            """,
            rows);
        try
        {
            foreach ((string list, string number, string cancelled) in new[]
            {
                ("/api/orders", "orderNumber", "Cancelled"),
                ("/api/shipments", "shipmentNumber", "Cancelled")
            })
            {
                // In any case, with blanks around it, from one field into the next, and with a wildcard.
                await AssertFoundAsync(runtime, admin, list, tag, 8);
                await AssertFoundAsync(runtime, admin, list, $"  {tag.ToUpperInvariant()} person ", 8);
                await AssertFoundAsync(runtime, admin, list, $"{tag}-7", 1);
                await AssertFoundAsync(runtime, admin, list, $"{tag}%person", 8);
                await AssertFoundAsync(runtime, admin, list, $"no {tag}", 0);

                // The caller's own rows only, whatever the term; and the search narrows the other filters.
                await AssertFoundAsync(runtime, buyer, list, tag, 5);
                await AssertFoundAsync(runtime, buyer, list, $"{tag}-7", 0);
                await AssertFoundAsync(runtime, admin, $"{list}?status={cancelled}", tag, 1);

                // The page and the total are of the rows found, newest first.
                JsonElement second = await GetJsonAsync(runtime, admin, $"{list}?search={tag}&page=2&pageSize=3");
                Assert.Equal(8, second.GetProperty("totalCount").GetInt32());
                Assert.True(second.GetProperty("hasNextPage").GetBoolean() && second.GetProperty("hasPreviousPage").GetBoolean());
                JsonElement[] items = [.. second.GetProperty("items").EnumerateArray()];
                Assert.Equal("4 5 6", string.Join(' ', items.Select(i => i.GetProperty(number).GetString()!.Split('-')[^1])));
                AssertFields(runtime, "found row", items[0], list == "/api/orders" ? OrderFields : ShipmentFields);
                JsonElement past = await GetJsonAsync(runtime, admin, $"{list}?search={tag}&page=9&pageSize=3");
                Assert.Empty(past.GetProperty("items").EnumerateArray());
                Assert.Equal(8, past.GetProperty("totalCount").GetInt32());
                await AssertEachRowOnceAcrossPagesAsync(runtime, "found rows", admin, $"{list}?search={tag}", 8);
            }

            await AssertFoundAsync(runtime, admin, "/api/orders", $"mail7@{tag}.test", 1);
            await AssertFoundAsync(runtime, admin, "/api/orders?mineOnly=true", tag, 0);
            await AssertFoundAsync(runtime, warehouse, "/api/shipments", $"ord-{tag}-7", 1);

            JsonElement line = (await GetJsonAsync(runtime, buyer, "/api/orders?pageSize=100")).GetProperty("items").EnumerateArray()
                .First(o => o.GetProperty("items").GetArrayLength() > 0);
            JsonElement found = Assert.Single((await GetJsonAsync(
                runtime, buyer, $"/api/orders?search={line.GetProperty("orderNumber").GetString()}")).GetProperty("items").EnumerateArray());
            Assert.Equal(line.GetProperty("items").GetRawText(), found.GetProperty("items").GetRawText());
        }
        finally
        {
            await db.ExecuteAsync(
                """
                DELETE FROM orders.orders WHERE customer_name = @tag || ' Person';
                DELETE FROM shipments.shipments WHERE recipient_name = @tag || ' Person';
                """,
                rows);
        }

        // Stock by SKU and product name, purchase orders also by supplier and by the number that a console shows.
        JsonElement purchase = (await GetJsonAsync(runtime, warehouse, "/api/inventory/purchase-orders?pageSize=100"))
            .GetProperty("items").EnumerateArray().First();
        string sku = purchase.GetProperty("sku").GetString()!;
        string product = purchase.GetProperty("productName").GetString()!;
        string supplier = purchase.GetProperty("supplier").GetString()!;
        string purchaseId = purchase.GetProperty("id").GetString()!;
        foreach (string term in new[] { sku.ToLowerInvariant(), $" {product.ToUpperInvariant()} ", $"{sku} {product}" })
        {
            Assert.Contains(await FindAsync(runtime, anonClient, "/api/inventory/stock", term), s => s.GetProperty("sku").GetString() == sku);
        }

        Assert.All(await FindAsync(runtime, anonClient, "/api/inventory/stock?lowStockOnly=true", sku), s => Assert.True(s.GetProperty("isLowStock").GetBoolean()));
        foreach (string term in new[] { sku.ToLowerInvariant(), product.ToUpperInvariant(), $" {supplier.ToLowerInvariant()} ", $"PO-{purchaseId[..8].ToUpperInvariant()}" })
        {
            Assert.Contains(
                await FindAsync(runtime, warehouse, "/api/inventory/purchase-orders", term),
                p => p.GetProperty("id").GetString() == purchaseId);
        }

        // Users by full name and email.
        await AssertFoundAsync(runtime, admin, "/api/users", " BUYER@example.com", 1);
        JsonElement user = Assert.Single(await FindAsync(runtime, admin, "/api/users", "buyer@example.com"));
        Assert.Contains(
            await FindAsync(runtime, admin, "/api/users", $"{user.GetProperty("firstName").GetString()} {user.GetProperty("lastName").GetString()}".ToUpperInvariant()),
            u => u.GetProperty("id").GetString() == user.GetProperty("id").GetString());

        // On every list, a term that is nowhere finds nothing, and a blank one filters nothing.
        foreach ((HttpClient client, string list) in new[]
        {
            (admin, "/api/orders"), (buyer, "/api/orders"), (admin, "/api/shipments"), (buyer, "/api/shipments"),
            (anonClient, "/api/inventory/stock"), (warehouse, "/api/inventory/purchase-orders"), (admin, "/api/users")
        })
        {
            await AssertFoundAsync(runtime, client, list, $"nothing-has-{tag}", 0);
            string whole = (await GetJsonAsync(runtime, client, list)).GetRawText();
            Assert.Equal(whole, (await GetJsonAsync(runtime, client, $"{list}?search=")).GetRawText());
            Assert.Equal(whole, (await GetJsonAsync(runtime, client, $"{list}?search=%20%20")).GetRawText());
        }

        await VerifyInventoryOverviewAsync(runtime, baseUri, anonClient, buyer, warehouse, db);
    }

    /// <summary>The stock totals for everyone, the purchase order totals only for those who may read purchase orders.</summary>
    private static async Task VerifyInventoryOverviewAsync(
        string runtime, Uri baseUri, HttpClient anonClient, HttpClient buyer, HttpClient warehouse, NpgsqlConnection db)
    {
        (long onHand, long reserved) = await db.QuerySingleAsync<(long, long)>(
            "SELECT SUM(quantity_on_hand)::bigint, SUM(quantity_reserved)::bigint FROM inventory.stock_items");
        (long outstanding, long onOrder) = await db.QuerySingleAsync<(long, long)>(
            """
            SELECT COUNT(*), COALESCE(SUM(ordered_quantity - received_quantity), 0)::bigint
            FROM inventory.purchase_orders
            WHERE status IN ('Open', 'PartiallyReceived')
            """);
        using HttpClient expired = new() { BaseAddress = baseUri };
        expired.DefaultRequestHeaders.Authorization = new AuthenticationHeaderValue("Bearer", "not-a-valid-token");

        foreach ((HttpClient client, bool readsPurchaseOrders) in new[] { (anonClient, false), (expired, false), (buyer, false), (warehouse, true) })
        {
            JsonElement overview = await GetJsonAsync(runtime, client, "/api/inventory/overview");
            AssertFields(runtime, "inventory overview", overview, InventoryOverviewFields);
            Assert.Equal(onHand, overview.GetProperty("quantityOnHand").GetInt64());
            Assert.Equal(reserved, overview.GetProperty("quantityReserved").GetInt64());
            Assert.Equal(onHand - reserved, overview.GetProperty("availableQuantity").GetInt64());
            JsonElement count = overview.GetProperty("outstandingPurchaseOrderCount");
            JsonElement units = overview.GetProperty("quantityOnOrder");
            if (readsPurchaseOrders)
            {
                Assert.Equal(outstanding, count.GetInt64());
                Assert.Equal(onOrder, units.GetInt64());
            }
            else
            {
                Assert.True(
                    count.ValueKind == JsonValueKind.Null && units.ValueKind == JsonValueKind.Null,
                    $"[{runtime}] A caller without inventory:modify must not see purchase order totals, got {overview.GetRawText()}.");
            }
        }
    }

    private static async Task<JsonElement[]> FindAsync(string runtime, HttpClient client, string list, string term)
    {
        string separator = list.Contains('?', StringComparison.Ordinal) ? "&" : "?";
        JsonElement page = await GetJsonAsync(runtime, client, $"{list}{separator}search={Uri.EscapeDataString(term)}&pageSize=100");
        return [.. page.GetProperty("items").EnumerateArray()];
    }

    private static async Task AssertFoundAsync(string runtime, HttpClient client, string list, string term, int expected)
    {
        int found = (await FindAsync(runtime, client, list, term)).Length;
        Assert.True(found == expected, $"[{runtime}] Searching {list} for '{term}' must find {expected} rows, found {found}.");
    }
}
