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

    private static async Task VerifySearchAndInventoryOverviewAsync(string runtime, SeededUsers seeded, HttpClient anonClient, NpgsqlConnection db)
    {
        HttpClient admin = await seeded.AdminAsync();
        HttpClient buyer = await seeded.BuyerAsync();
        HttpClient warehouse = await seeded.WarehouseAsync();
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

            await AssertSearchConcurrencyAsync(runtime, admin, db, tag);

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
        string prefix = $"PO-{purchaseId[..8].ToUpperInvariant()}";
        string label = $"{prefix}-{purchaseId[^8..].ToUpperInvariant()}";
        foreach (string term in new[] { sku.ToLowerInvariant(), product.ToUpperInvariant(), $" {supplier.ToLowerInvariant()} ", prefix, label })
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

        await VerifyListFiltersAsync(runtime, anonClient, admin, warehouse, db);
        await VerifyInventoryOverviewAsync(runtime, anonClient.BaseAddress!, anonClient, buyer, warehouse, db);
    }

    /// <summary>The status and role filters, and low stock first: the views of a console over a whole list.</summary>
    private static async Task VerifyListFiltersAsync(
        string runtime, HttpClient anonClient, HttpClient admin, HttpClient warehouse, NpgsqlConnection db)
    {
        // One stock item in each status, a purchase order in each status, and a deactivated user.
        string tag = $"Filter{Guid.NewGuid().ToString("N")[..8]}";
        object rows = new { tag, userId = Guid.NewGuid() };
        await db.ExecuteAsync(
            """
            INSERT INTO inventory.stock_items (id, product_id, sku, product_name, quantity_on_hand, quantity_reserved, reorder_threshold,
                is_discontinued, updated_at_utc)
            SELECT gen_random_uuid(), gen_random_uuid(), upper(@tag) || '-' || s.n, @tag || ' ' || s.name, s.on_hand, 2, 5, s.gone, now()
            FROM (VALUES (1, 'Z in stock', 8, false), (2, 'Y low', 7, false), (3, 'X out', 2, false), (4, 'W gone', 2, true)) AS s (n, name, on_hand, gone);

            INSERT INTO inventory.purchase_orders (id, product_id, supplier, ordered_quantity, received_quantity, status, created_at_utc, updated_at_utc)
            SELECT gen_random_uuid(), s.product_id, @tag, 5, 0, p.status, now(), now()
            FROM inventory.stock_items s
            CROSS JOIN (VALUES ('Open'), ('PartiallyReceived'), ('Received'), ('Cancelled')) AS p (status)
            WHERE s.sku = upper(@tag) || '-1';

            INSERT INTO users.users (id, email, first_name, last_name, identity_id, is_active, created_at_utc)
            VALUES (@userId, lower(@tag) || '@example.com', @tag, 'Former', @tag, false, now());
            INSERT INTO users.user_roles (user_id, role_name) VALUES (@userId, 'CatalogManager');
            """,
            rows);
        try
        {
            const string stock = "/api/inventory/stock";
            foreach ((string filter, string expected) in new[]
            {
                ("status=InStock", "1"), ("status=LowStock", "2"), ("status=%20OutOfStock%20", "3"), ("status=Discontinued", "4"),
                ("lowStockOnly=true", "2 3"), ("lowStockOnly=true&status=LowStock", "2"), ("status=lowstock", ""),
                ("status=", "1 2 3 4"), ("lowStockFirst=false", "1 2 3 4"), ("lowStockFirst=true", "3 2 4 1"),
                ("lowStockFirst=true&lowStockOnly=true", "3 2")
            })
            {
                string found = string.Join(' ', (await FindAsync(runtime, anonClient, $"{stock}?{filter}", tag))
                    .Select(s => s.GetProperty("sku").GetString()!.Split('-')[^1]));
                Assert.True(found == expected, $"[{runtime}] {stock}?{filter} must list items {expected}, got {found}.");
            }

            JsonElement second = await GetJsonAsync(runtime, anonClient, $"{stock}?search={tag}&lowStockFirst=true&page=2&pageSize=1");
            Assert.EndsWith("-2", Assert.Single(second.GetProperty("items").EnumerateArray()).GetProperty("sku").GetString(), StringComparison.Ordinal);
            Assert.Equal(4, second.GetProperty("totalCount").GetInt32());

            const string purchases = "/api/inventory/purchase-orders";
            await AssertFoundAsync(runtime, warehouse, $"{purchases}?status=", tag, 4);
            await AssertFoundAsync(runtime, warehouse, $"{purchases}?status=Outstanding", tag, 2);
            await AssertFoundAsync(runtime, warehouse, $"{purchases}?status=Received", tag, 1);
            await AssertFoundAsync(runtime, warehouse, $"{purchases}?status=Unknown", tag, 0);
            foreach (JsonElement order in (await GetJsonAsync(runtime, warehouse, $"{purchases}?status=Outstanding")).GetProperty("items").EnumerateArray())
            {
                Assert.True(order.GetProperty("status").GetString() is "Open" or "PartiallyReceived");
            }

            const string users = "/api/users";
            await AssertFoundAsync(runtime, admin, $"{users}?role=CatalogManager&status=Deactivated", tag, 1);
            await AssertFoundAsync(runtime, admin, $"{users}?role=Admin", tag, 0);
            await AssertFoundAsync(runtime, admin, $"{users}?status=Active", tag, 0);
            JsonElement[] admins = [.. (await GetJsonAsync(runtime, admin, $"{users}?role=Admin&status=Active")).GetProperty("items").EnumerateArray()];
            Assert.Contains(admins, u => u.GetProperty("email").GetString() == "admin@example.com");
            Assert.All(admins, u => Assert.Contains(u.GetProperty("roles").EnumerateArray(), r => r.GetString() == "Admin"));
        }
        finally
        {
            await db.ExecuteAsync(
                """
                DELETE FROM users.users WHERE id = @userId;
                DELETE FROM inventory.purchase_orders WHERE supplier = @tag;
                DELETE FROM inventory.stock_items WHERE product_name LIKE @tag || ' %';
                """,
                rows);
        }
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

    private static async Task AssertSearchConcurrencyAsync(string runtime, HttpClient admin, NpgsqlConnection db, string tag)
    {
        // Hold admitted scans at the database while the remaining searches queue outside it.
        int limit = runtime is "typescript" or "python" ? 1 : 2;
        await using NpgsqlTransaction gate = await db.BeginTransactionAsync();
        await db.ExecuteAsync("LOCK TABLE orders.orders, shipments.shipments IN ACCESS EXCLUSIVE MODE", transaction: gate);
        // Exceed the 64-connection pool so queuing after checkout would starve an unrelated read.
        Task searches = Task.WhenAll(Enumerable.Range(0, 72).Select(i =>
            AssertFoundAsync(runtime, admin, i % 2 == 0 ? "/api/orders" : "/api/shipments", $"{tag}-{(i % 8) + 1}", 1)));
        try
        {
            Task<int> BlockedScansAsync() => db.ExecuteScalarAsync<int>(
                """
                SELECT count(DISTINCT pid)::int FROM pg_locks
                WHERE NOT granted AND mode = 'AccessShareLock'
                    AND relation IN ('orders.orders'::regclass, 'shipments.shipments'::regclass)
                    AND pg_backend_pid() = ANY(pg_blocking_pids(pid))
                """, transaction: gate);

            using CancellationTokenSource timeout = new(TimeSpan.FromSeconds(10));
            while (await BlockedScansAsync() < limit)
            {
                await Task.Delay(20, timeout.Token);
            }

            await GetJsonAsync(runtime, admin, "/api/users/me").WaitAsync(timeout.Token);
            Assert.Equal(limit, await BlockedScansAsync());
        }
        finally
        {
            await gate.RollbackAsync();
            await searches;
        }
    }

    private static async Task AssertFoundAsync(string runtime, HttpClient client, string list, string term, int expected)
    {
        int found = (await FindAsync(runtime, client, list, term)).Length;
        Assert.True(found == expected, $"[{runtime}] Searching {list} for '{term}' must find {expected} rows, found {found}.");
    }
}
