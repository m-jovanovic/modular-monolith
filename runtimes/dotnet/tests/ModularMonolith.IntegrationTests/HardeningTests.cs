using System.Net;
using Dapper;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Diagnostics.HealthChecks;
using ModularMonolith.Common;
using ModularMonolith.Common.Auth;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Outbox;
using ModularMonolith.Modules.Catalog.Database;
using ModularMonolith.Modules.Catalog.Features.Categories;
using ModularMonolith.Modules.Inventory.Features.Reservations;
using ModularMonolith.Modules.Inventory.Features.Stock;
using ModularMonolith.Modules.Orders.Database;
using ModularMonolith.Modules.Orders.Features.Orders;
using ModularMonolith.Modules.Shipments.Features.Shipments;
using ModularMonolith.Modules.Users.Features.Users;
using Npgsql;
using Xunit;

namespace ModularMonolith.IntegrationTests;

public sealed class HardeningTests(ModularMonolithWebAppFactory factory) : IClassFixture<ModularMonolithWebAppFactory>
{
    [Fact]
    public async Task UserPageAndCount_SeeTheSameCommittedRows()
    {
        await using AsyncServiceScope scope = factory.Services.CreateAsyncScope();
        GetUsersQueryHandler users = scope.ServiceProvider.GetRequiredService<GetUsersQueryHandler>();
        string term = Guid.CreateVersion7().ToString("N");
        const string insert = """
            INSERT INTO users.users (id, email, first_name, last_name, identity_id, is_active, created_at_utc)
            VALUES (gen_random_uuid(), @email, 'Page', 'Test', gen_random_uuid()::text, true, now())
            """;
        await using NpgsqlConnection writer = new(factory.ConnectionString);
        await writer.OpenAsync();
        await writer.ExecuteAsync(insert, new { email = $"{term}1@example.com" });

        // Only the page joins user_roles. Hold it until the count has run and another user commits.
        await using NpgsqlTransaction transaction = await writer.BeginTransactionAsync();
        await writer.ExecuteAsync("LOCK TABLE users.user_roles IN ACCESS EXCLUSIVE MODE", transaction: transaction);
        Task<Result<PagedList<UserResponse>>> pending = users.Handle(new GetUsersQuery(SearchTerm: term));
        await using NpgsqlConnection observer = new(factory.ConnectionString);
        const string blocked = "SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE @pid = ANY(pg_blocking_pids(pid)))";
        using CancellationTokenSource timeout = new(TimeSpan.FromSeconds(10));
        while (!await observer.ExecuteScalarAsync<bool>(blocked, new { pid = writer.ProcessID }))
        {
            await Task.Delay(20, timeout.Token);
        }

        await writer.ExecuteAsync(insert, new { email = $"{term}2@example.com" }, transaction);
        await transaction.CommitAsync();
        PagedList<UserResponse> page = (await pending).ValueOrThrow;
        Assert.Equal(1, page.TotalCount);
        Assert.Single(page.Items);

        PagedList<UserResponse> pastEnd = (await users.Handle(new GetUsersQuery(Page: 3, PageSize: 1, SearchTerm: term))).ValueOrThrow;
        Assert.Equal(2, pastEnd.TotalCount);
        Assert.Empty(pastEnd.Items);
    }

    [Fact]
    public async Task ConcurrentFirstSignIns_ResolveOneAccountWithoutLinkingByEmail()
    {
        string key = Guid.NewGuid().ToString("N");
        ExternalIdentityInfo identity = new($"example|{key}", $"{key}@example.test", "First", "Login");
        Guid[] ids = await Task.WhenAll(Enumerable.Range(0, 6).Select(async _ =>
        {
            await using AsyncServiceScope scope = factory.Services.CreateAsyncScope();
            IPermissionService permissions = scope.ServiceProvider.GetRequiredService<IPermissionService>();
            return (await permissions.GetOrProvisionExternalUserAsync(identity)).ValueOrThrow.UserId;
        }));
        Assert.Single(ids.Distinct());

        await using AsyncServiceScope other = factory.Services.CreateAsyncScope();
        IPermissionService service = other.ServiceProvider.GetRequiredService<IPermissionService>();
        var existing = await service.GetOrProvisionExternalUserAsync(identity with { Email = "changed@example.test" });
        Assert.Equal(identity.Email, existing.ValueOrThrow.Email);
        var conflict = await service.GetOrProvisionExternalUserAsync(identity with { IdentityId = $"other|{key}" });
        Assert.Equal("Users.EmailAlreadyInUse", conflict.Error.Code);
    }

    [Fact]
    public async Task Readiness_RejectsAMissingSchemaOnAReachableDatabase()
    {
        ServiceCollection services = new();
        services.AddLogging();
        services.AddSingleton(factory.Services.GetRequiredService<NpgsqlDataSource>());
        services.AddModuleDatabase<CatalogDbContext>("Missing", "missing_schema");
        await using ServiceProvider provider = services.BuildServiceProvider();

        HealthReport report = await provider.GetRequiredService<HealthCheckService>().CheckHealthAsync();
        HealthReportEntry entry = report.Entries["schema:missing_schema"];
        Assert.Equal(HealthStatus.Unhealthy, entry.Status);
        Assert.Null(entry.Exception);
    }

    [Fact]
    public async Task SagaTransitions_AtTheSameTimestamp_PersistStatusAndLateTrackingDetails()
    {
        using HttpClient admin = await factory.CreateAuthenticatedClientAsync("admin@example.com", "Demo!Admin123");
        using HttpClient buyer = await factory.CreateAuthenticatedClientAsync("buyer@example.com", "Demo!Buyer123");
        Guid productId = await factory.CreateStockedProductAsync(admin, admin, "TICK", 3);
        Guid id = await buyer.PlaceOrderAsync(productId, 1);
        await factory.WaitForAsyncProcessingAsync();

        await using AsyncServiceScope scope = factory.Services.CreateAsyncScope();
        OrdersDb db = scope.ServiceProvider.GetRequiredService<OrdersDb>();
        await db.ApplySagaChangeAsync(id, o => o.MarkDelivered(o.UpdatedAtUtc), CancellationToken.None);
        await db.ApplySagaChangeAsync(id, o => o.MarkShipped("DHL", "TRACK", o.UpdatedAtUtc), CancellationToken.None);

        OrderResponse order = (await buyer.GetFromJsonAsync<OrderResponse>($"/api/orders/{id}"))!;
        Assert.Equal("Delivered", order.Status);
        Assert.Equal("TRACK", order.TrackingCode);
    }

    [Fact]
    public async Task PlaceOrder_WithTheSameIdempotencyKey_CreatesOneOrder()
    {
        await factory.WaitForAsyncProcessingAsync();
        using HttpClient admin = await factory.CreateAuthenticatedClientAsync("admin@example.com", "Demo!Admin123");
        using HttpClient buyer = await factory.CreateAuthenticatedClientAsync("buyer@example.com", "Demo!Buyer123");
        using HttpClient warehouse = await factory.CreateAuthenticatedClientAsync("warehouse@example.com", "Demo!Warehouse123");
        Guid productId = await factory.CreateStockedProductAsync(admin, warehouse, "IDEM", 5);

        string key = $"checkout-{Guid.CreateVersion7():N}";
        Guid[] orderIds = await Task.WhenAll(Enumerable.Range(0, 3).Select(_ => buyer.PlaceOrderAsync(productId, 1, key)));

        Assert.Single(orderIds.Distinct());
        Assert.Matches("^ORD-\\d{8}-[0-9A-F]{12}$", (await buyer.GetFromJsonAsync<OrderResponse>($"/api/orders/{orderIds[0]}"))!.OrderNumber);

        await using NpgsqlConnection connection = new(factory.ConnectionString);
        Assert.Equal(1, await connection.ExecuteScalarAsync<int>(
            "SELECT COUNT(*)::int FROM orders.orders WHERE idempotency_key = @key", new { key }));

        // A different key is a different order; an oversized key is a validation error.
        Assert.NotEqual(orderIds[0], await buyer.PlaceOrderAsync(productId, 1, $"{key}-2"));
        using HttpRequestMessage oversized = CommerceTestExtensions.OrderRequest(productId, 1, new string('k', 101));
        Assert.Equal(HttpStatusCode.BadRequest, (await buyer.SendAsync(oversized)).StatusCode);
    }

    [Fact]
    public async Task CancelOrder_IsRefused_OnceTheWarehouseStartsPicking()
    {
        await factory.WaitForAsyncProcessingAsync();
        using HttpClient admin = await factory.CreateAuthenticatedClientAsync("admin@example.com", "Demo!Admin123");
        using HttpClient buyer = await factory.CreateAuthenticatedClientAsync("buyer@example.com", "Demo!Buyer123");
        using HttpClient warehouse = await factory.CreateAuthenticatedClientAsync("warehouse@example.com", "Demo!Warehouse123");
        Guid productId = await factory.CreateStockedProductAsync(admin, warehouse, "PICK", 4);

        Guid orderId = await buyer.PlaceOrderAsync(productId, 2);
        await factory.WaitForAsyncProcessingAsync();
        ShipmentResponse shipment = (await warehouse.GetFromJsonAsync<PagedList<ShipmentResponse>>("/api/shipments?pageSize=100"))!
            .Items.Single(s => s.OrderId == orderId);
        Assert.Matches("^SHP-\\d{8}-[0-9A-F]{12}$", shipment.ShipmentNumber);

        string pick = $"/api/shipments/{shipment.Id}/start-picking";
        HttpResponseMessage[] attempts = await Task.WhenAll(warehouse.PostAsync(pick, null), warehouse.PostAsync(pick, null));
        Assert.Single(attempts, response => response.StatusCode == HttpStatusCode.NoContent);
        Assert.Single(attempts, response => response.StatusCode == HttpStatusCode.Conflict);
        await factory.WaitForAsyncProcessingAsync();

        using HttpResponseMessage cancel = await buyer.PostAsJsonAsync($"/api/orders/{orderId}/cancel", new { reason = "Changed my mind" });
        Assert.Equal(HttpStatusCode.Conflict, cancel.StatusCode);
        Assert.Contains("Orders.FulfilmentStarted", await cancel.Content.ReadAsStringAsync(), StringComparison.Ordinal);

        // A cancellation that reaches Shipments after picking started (Orders had not heard yet) is refused there:
        // the shipment goes on, nothing is recorded as cancelled, and Inventory keeps the stock reserved.
        await using (AsyncServiceScope scope = factory.Services.CreateAsyncScope())
        {
            CancelShipmentByOrderCommandHandler lateCancel = scope.ServiceProvider.GetRequiredService<CancelShipmentByOrderCommandHandler>();
            await lateCancel.Handle(new CancelShipmentByOrderCommand(orderId, "ORD-LATE"));
        }

        await factory.WaitForAsyncProcessingAsync();
        await using NpgsqlConnection conn = new(factory.ConnectionString);
        Assert.Equal("Picking", (await warehouse.GetFromJsonAsync<ShipmentResponse>($"/api/shipments/{shipment.Id}"))!.Status);
        Assert.False(await conn.ExecuteScalarAsync<bool>(
            "SELECT EXISTS (SELECT 1 FROM shipments.cancelled_orders WHERE order_id = @orderId)", new { orderId }));
        Assert.Equal(2, (await warehouse.GetFromJsonAsync<StockItemResponse>($"/api/inventory/stock/{productId}"))!.QuantityReserved);

        // Stock stays reserved for the shipment and leaves on dispatch.
        Assert.Equal(HttpStatusCode.NoContent, (await warehouse.PostAsJsonAsync(
            $"/api/shipments/{shipment.Id}/dispatch", new { carrier = "DHL", trackingCode = (string?)null })).StatusCode);
        await factory.WaitForAsyncProcessingAsync();
        StockItemResponse stock = (await warehouse.GetFromJsonAsync<StockItemResponse>($"/api/inventory/stock/{productId}"))!;
        Assert.Equal(2, stock.QuantityOnHand);
        Assert.Equal(0, stock.QuantityReserved);
        Assert.Equal("Shipped", (await buyer.GetFromJsonAsync<OrderResponse>($"/api/orders/{orderId}"))!.Status);
    }

    [Fact]
    public async Task DispatchAfterRelease_TakesOnlyOnHandStock_AndLeavesOtherReservationsAlone()
    {
        await factory.WaitForAsyncProcessingAsync();
        using HttpClient admin = await factory.CreateAuthenticatedClientAsync("admin@example.com", "Demo!Admin123");
        using HttpClient warehouse = await factory.CreateAuthenticatedClientAsync("warehouse@example.com", "Demo!Warehouse123");
        Guid productId = await factory.CreateStockedProductAsync(admin, warehouse, "RLS", 10);
        StockItemResponse before = (await warehouse.GetFromJsonAsync<StockItemResponse>($"/api/inventory/stock/{productId}"))!;

        await using AsyncServiceScope scope = factory.Services.CreateAsyncScope();
        ReserveOrderStockCommandHandler reserve = scope.ServiceProvider.GetRequiredService<ReserveOrderStockCommandHandler>();
        ReleaseOrderStockCommandHandler release = scope.ServiceProvider.GetRequiredService<ReleaseOrderStockCommandHandler>();
        CommitDispatchedStockCommandHandler commit = scope.ServiceProvider.GetRequiredService<CommitDispatchedStockCommandHandler>();

        Guid cancelledOrder = Guid.CreateVersion7();
        Guid otherOrder = Guid.CreateVersion7();
        foreach ((Guid orderId, int quantity) in new[] { (cancelledOrder, 3), (otherOrder, 4) })
        {
            Assert.True((await reserve.Handle(new ReserveOrderStockCommand(
                orderId, $"ORD-T-{orderId:N}"[..20], "Dock", "1 Street", "Austin", "USA", "78701",
                [new ReserveOrderStockLine(productId, before.Sku, before.ProductName, quantity)]))).IsSuccess);
        }

        // The order was cancelled before the shipment's dispatch event arrived.
        await release.Handle(new ReleaseOrderStockCommand(cancelledOrder, "ORD-T"));
        await commit.Handle(new CommitDispatchedStockCommand(cancelledOrder, "SHP-T-1"));
        await commit.Handle(new CommitDispatchedStockCommand(cancelledOrder, "SHP-T-1"));

        StockItemResponse after = (await warehouse.GetFromJsonAsync<StockItemResponse>($"/api/inventory/stock/{productId}"))!;
        Assert.Equal(before.QuantityOnHand - 3, after.QuantityOnHand);
        Assert.Equal(4, after.QuantityReserved);
    }

    [Fact]
    public async Task MessageRetention_PurgesOnlyExpiredProcessedMessages()
    {
        await factory.WaitForAsyncProcessingAsync();
        await using NpgsqlConnection connection = new(factory.ConnectionString);
        Guid expiredOutbox = Guid.CreateVersion7();
        Guid freshOutbox = Guid.CreateVersion7();
        Guid pendingOutbox = Guid.CreateVersion7();
        Guid expiredInbox = Guid.CreateVersion7();
        Guid freshInbox = Guid.CreateVersion7();
        DateTime old = DateTime.UtcNow.AddDays(-30);
        await connection.ExecuteAsync(
            """
            INSERT INTO catalog.outbox_messages (id, type, content, occurred_on_utc, processed_on_utc, attempt_count, next_attempt_on_utc)
            VALUES (@expiredOutbox, 'test', '{}', @old, @old, 0, NULL),
                   (@freshOutbox, 'test', '{}', now(), now(), 0, NULL),
                   (@pendingOutbox, 'test', '{}', @old, NULL, 10, NULL);
            INSERT INTO catalog.outbox_message_consumers (outbox_message_id, name) VALUES (@expiredOutbox, 'test.consumer');
            INSERT INTO catalog.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc)
            VALUES (@expiredInbox, 'test', '{}', @old, @old), (@freshInbox, 'test', '{}', now(), now());
            INSERT INTO catalog.inbox_message_consumers (inbox_message_id, name) VALUES (@expiredInbox, 'test.consumer');
            """,
            new { expiredOutbox, freshOutbox, pendingOutbox, expiredInbox, freshInbox, old });

        await using AsyncServiceScope scope = factory.Services.CreateAsyncScope();
        NpgsqlDataSource dataSource = scope.ServiceProvider.GetRequiredService<NpgsqlDataSource>();
        Assert.Equal(0, await MessageRetention.PurgeAsync(dataSource, "catalog", 0, CancellationToken.None));
        Assert.True(await MessageRetention.PurgeAsync(dataSource, "catalog", 7, CancellationToken.None) >= 2);

        Guid[] remaining = (await connection.QueryAsync<Guid>(
            """
            SELECT id FROM catalog.outbox_messages WHERE id = ANY(@ids)
            UNION ALL SELECT id FROM catalog.inbox_messages WHERE id = ANY(@ids)
            UNION ALL SELECT outbox_message_id FROM catalog.outbox_message_consumers WHERE outbox_message_id = ANY(@ids)
            UNION ALL SELECT inbox_message_id FROM catalog.inbox_message_consumers WHERE inbox_message_id = ANY(@ids)
            """,
            new { ids = new[] { expiredOutbox, freshOutbox, pendingOutbox, expiredInbox, freshInbox } })).ToArray();
        Assert.Equal(new[] { freshInbox, freshOutbox, pendingOutbox }.Order(), remaining.Order());

        await connection.ExecuteAsync(
            "DELETE FROM catalog.outbox_messages WHERE id = ANY(@ids); DELETE FROM catalog.inbox_messages WHERE id = ANY(@ids);",
            new { ids = new[] { freshOutbox, pendingOutbox, freshInbox } });
    }

    [Fact]
    public async Task Customers_CannotReadInventoryMovements()
    {
        using HttpClient buyer = await factory.CreateAuthenticatedClientAsync("buyer@example.com", "Demo!Buyer123");
        Assert.Equal(HttpStatusCode.Forbidden, (await buyer.GetAsync("/api/inventory/movements")).StatusCode);
    }

    [Fact]
    public async Task PlaceOrder_WithMissingNullOrTooManyItems_IsAValidationError()
    {
        using HttpClient buyer = await factory.CreateAuthenticatedClientAsync("buyer@example.com", "Demo!Buyer123");
        const string address =
            "\"shippingStreet\":\"1 Hardening Way\",\"shippingCity\":\"Austin\",\"shippingCountry\":\"USA\",\"shippingPostalCode\":\"78701\"";
        string line = $"{{\"productId\":\"{Guid.NewGuid()}\",\"quantity\":1}}";

        (string Body, string ErrorCode)[] cases =
        [
            ($"{{{address}}}", "Items.NotEmpty"),
            ($"{{{address},\"items\":null}}", "Items.NotEmpty"),
            ($"{{{address},\"items\":[null]}}", "Items[0].ProductId.NotEmpty"),
            ($"{{{address},\"items\":[{string.Join(',', Enumerable.Repeat(line, 101))}]}}", "Items.MaxLength")
        ];

        foreach ((string body, string errorCode) in cases)
        {
            using StringContent content = new(body, System.Text.Encoding.UTF8, "application/json");
            using HttpResponseMessage response = await buyer.PostAsync("/api/orders", content);
            Assert.Equal(HttpStatusCode.BadRequest, response.StatusCode);
            Assert.Contains(errorCode, await response.Content.ReadAsStringAsync(), StringComparison.Ordinal);
        }
    }

    [Theory]
    [InlineData("{\"items\":")]
    [InlineData("{\"items\":\"one\"}")]
    [InlineData("")]
    public async Task PlaceOrder_WithAnUnreadableBody_IsABadRequest(string body)
    {
        using HttpClient buyer = await factory.CreateAuthenticatedClientAsync("buyer@example.com", "Demo!Buyer123");
        using StringContent content = new(body, System.Text.Encoding.UTF8, "application/json");
        using HttpResponseMessage response = await buyer.PostAsync("/api/orders", content);
        Assert.Equal(HttpStatusCode.BadRequest, response.StatusCode);
        Assert.Contains("Request.InvalidJson", await response.Content.ReadAsStringAsync(), StringComparison.Ordinal);
    }

    [Fact]
    public async Task StockRejection_ForManyLines_IsStoredWithAReasonThatFitsItsColumn()
    {
        Guid orderId = Guid.CreateVersion7();
        ReserveOrderStockLine[] lines = Enumerable.Range(0, 100)
            .Select(i => new ReserveOrderStockLine(Guid.CreateVersion7(), $"MISSING-SKU-{i:D8}", "Missing", 1))
            .ToArray();

        await using (AsyncServiceScope scope = factory.Services.CreateAsyncScope())
        {
            ReserveOrderStockCommandHandler handler = scope.ServiceProvider.GetRequiredService<ReserveOrderStockCommandHandler>();
            Assert.True((await handler.Handle(new ReserveOrderStockCommand(
                orderId, "MANY-LINES", "Buyer", "Street", "City", "Country", "123", lines))).IsSuccess);
        }

        await factory.WaitForAsyncProcessingAsync();
        await using NpgsqlConnection connection = new(factory.ConnectionString);
        (string Status, string Reason) rejection = await connection.QuerySingleAsync<(string, string)>(
            "SELECT status, rejection_reason FROM inventory.stock_reservations WHERE order_id = @orderId",
            new { orderId });
        Assert.Equal("Rejected", rejection.Status);
        Assert.InRange(rejection.Reason.Length, 1, ReserveOrderStockCommandHandler.MaxRejectionReasonLength);
        Assert.EndsWith("more lines cannot be reserved.", rejection.Reason, StringComparison.Ordinal);
    }

    [Fact]
    public async Task MissingReservedStock_RollsBackReleaseAndDispatch()
    {
        await using AsyncServiceScope scope = factory.Services.CreateAsyncScope();
        IServiceProvider services = scope.ServiceProvider;
        Guid orderId = Guid.CreateVersion7();
        Guid productId = Guid.CreateVersion7();
        Assert.True((await services.GetRequiredService<ProvisionStockItemCommandHandler>().Handle(
            new ProvisionStockItemCommand(productId, $"MISS-{productId:N}", "Widget"))).IsSuccess);
        await using NpgsqlConnection connection = new(factory.ConnectionString);
        await connection.ExecuteAsync("UPDATE inventory.stock_items SET quantity_on_hand = 10 WHERE product_id = @productId", new { productId });
        Assert.True((await services.GetRequiredService<ReserveOrderStockCommandHandler>().Handle(
            new ReserveOrderStockCommand(orderId, "ORD-MISS", "Dock", "1 Street", "Austin", "USA", "78701",
                [new ReserveOrderStockLine(productId, "MISS", "Widget", 2)]))).IsSuccess);
        await factory.WaitForAsyncProcessingAsync();
        await connection.ExecuteAsync(
            """
            INSERT INTO inventory.stock_reservation_lines (id, stock_reservation_id, product_id, sku, product_name, quantity)
            SELECT gen_random_uuid(), id, gen_random_uuid(), 'MISSING', 'Missing', 1
            FROM inventory.stock_reservations WHERE order_id = @orderId
            """, new { orderId });
        const string count = "SELECT COUNT(*)::int FROM inventory.stock_movements WHERE product_id = @productId";
        int before = await connection.ExecuteScalarAsync<int>(count, new { productId });

        await Assert.ThrowsAsync<KeyNotFoundException>(() => services.GetRequiredService<ReleaseOrderStockCommandHandler>()
            .Handle(new ReleaseOrderStockCommand(orderId, "ORD-MISS")));
        await Assert.ThrowsAsync<KeyNotFoundException>(() => services.GetRequiredService<CommitDispatchedStockCommandHandler>()
            .Handle(new CommitDispatchedStockCommand(orderId, "SHP-MISS")));

        Assert.Equal("Reserved", await connection.ExecuteScalarAsync<string>(
            "SELECT status FROM inventory.stock_reservations WHERE order_id = @orderId", new { orderId }));
        Assert.False(await connection.ExecuteScalarAsync<bool>(
            "SELECT EXISTS (SELECT 1 FROM inventory.cancelled_orders WHERE order_id = @orderId)", new { orderId }));
        Assert.Equal(before, await connection.ExecuteScalarAsync<int>(count, new { productId }));
        Assert.Equal((10, 2), await connection.QuerySingleAsync<(int, int)>(
            "SELECT quantity_on_hand, quantity_reserved FROM inventory.stock_items WHERE product_id = @productId", new { productId }));
    }

    [Fact]
    public async Task RepeatedStockAndCancellationEvents_ChangeNothing()
    {
        await factory.WaitForAsyncProcessingAsync();
        await using AsyncServiceScope scope = factory.Services.CreateAsyncScope();
        IServiceProvider services = scope.ServiceProvider;
        Guid productId = Guid.CreateVersion7();
        Assert.True((await services.GetRequiredService<ProvisionStockItemCommandHandler>().Handle(
            new ProvisionStockItemCommand(productId, $"RPT-{productId.ToString("N")[^6..]}", "Repeat"))).IsSuccess);
        await using NpgsqlConnection connection = new(factory.ConnectionString);
        await connection.ExecuteAsync("UPDATE inventory.stock_items SET quantity_on_hand = 10 WHERE product_id = @productId", new { productId });

        ReserveOrderStockCommandHandler reserve = services.GetRequiredService<ReserveOrderStockCommandHandler>();
        ReleaseOrderStockCommandHandler release = services.GetRequiredService<ReleaseOrderStockCommandHandler>();
        CommitDispatchedStockCommandHandler commit = services.GetRequiredService<CommitDispatchedStockCommandHandler>();
        Guid shipped = Guid.CreateVersion7();
        Guid released = Guid.CreateVersion7();
        foreach ((Guid orderId, int quantity) in new[] { (shipped, 3), (released, 2) })
        {
            Assert.True((await reserve.Handle(new ReserveOrderStockCommand(
                orderId, $"ORD-R-{orderId:N}"[..20], "Dock", "1 Street", "Austin", "USA", "78701",
                [new ReserveOrderStockLine(productId, "RPT", "Repeat", quantity)]))).IsSuccess);
        }

        for (int delivery = 0; delivery < 2; delivery++)
        {
            await commit.Handle(new CommitDispatchedStockCommand(shipped, "SHP-RPT"));
            await release.Handle(new ReleaseOrderStockCommand(released, "ORD-RPT"));
        }

        // The goods have left: a late release must not put them back. An unknown order is somebody else's.
        await release.Handle(new ReleaseOrderStockCommand(shipped, "ORD-RPT"));
        await commit.Handle(new CommitDispatchedStockCommand(Guid.CreateVersion7(), "SHP-NONE"));

        Assert.Equal((7, 0), await connection.QuerySingleAsync<(int, int)>(
            "SELECT quantity_on_hand, quantity_reserved FROM inventory.stock_items WHERE product_id = @productId", new { productId }));

        Guid cancelled = Guid.CreateVersion7();
        CancelShipmentByOrderCommandHandler cancel = services.GetRequiredService<CancelShipmentByOrderCommandHandler>();
        for (int delivery = 0; delivery < 2; delivery++)
        {
            await cancel.Handle(new CancelShipmentByOrderCommand(cancelled, "ORD-RPT"));
        }

        Assert.Equal(1, await connection.ExecuteScalarAsync<int>(
            "SELECT COUNT(*)::int FROM shipments.outbox_messages WHERE content::text LIKE '%' || @order || '%'",
            new { order = cancelled.ToString() }));
        await factory.WaitForAsyncProcessingAsync();
    }

    [Fact]
    public async Task ARequestThatLosesARace_OnAUniqueKey_IsAnsweredWithoutAServerError()
    {
        await factory.WaitForAsyncProcessingAsync();
        using HttpClient admin = await factory.CreateAuthenticatedClientAsync("admin@example.com", "Demo!Admin123");
        using HttpClient buyer = await factory.CreateAuthenticatedClientAsync("buyer@example.com", "Demo!Buyer123");
        string token = Guid.CreateVersion7().ToString("N")[^8..];
        CategoryResponse[] categories = (await admin.GetFromJsonAsync<CategoryResponse[]>("/api/catalog/categories"))!;

        // Each request passes its existence check while the competing row is uncommitted, then loses on the index.
        string slug = $"race-{token}";
        await AssertConflictAsync("Catalog.", await WhileRowIsUncommittedAsync(
            "INSERT INTO catalog.categories (id, slug, name, description, created_at_utc) VALUES (@id, @slug, 'Race', '', now())",
            new { id = Guid.CreateVersion7(), slug },
            () => admin.PostAsJsonAsync("/api/catalog/categories", new { slug, name = "Race", description = "" })));

        string sku = $"RACE-{token.ToUpperInvariant()}";
        await AssertConflictAsync("Catalog.", await WhileRowIsUncommittedAsync(
            """
            INSERT INTO catalog.products (id, category_id, sku, name, description, unit_price, currency, weight_grams, status, created_at_utc, updated_at_utc)
            VALUES (@id, @categoryId, @sku, 'Race', '', 1, 'USD', 1, 'Draft', now(), now())
            """,
            new { id = Guid.CreateVersion7(), categoryId = categories[0].Id, sku },
            () => admin.PostAsJsonAsync("/api/catalog/products", new
            {
                categoryId = categories[0].Id,
                sku,
                name = "Race",
                description = "",
                unitPrice = 1m,
                currency = "USD",
                weightGrams = 1,
                publishImmediately = false
            })));

        string email = $"race-{token}@example.com";
        await AssertConflictAsync("Users.EmailAlreadyInUse", await WhileRowIsUncommittedAsync(
            """
            INSERT INTO users.users (id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc)
            VALUES (@id, @email, 'Race', 'Race', 'x', @email, true, now())
            """,
            new { id = Guid.CreateVersion7(), email },
            () => admin.PostAsJsonAsync("/api/users/register", new { email, password = "Demo!Race1234", firstName = "Race", lastName = "Race" })));

        // The loser of an idempotency-key race gets the order that won.
        Guid winner = Guid.CreateVersion7();
        Guid productId = await factory.CreateStockedProductAsync(admin, admin, "RACE", 5);
        await using NpgsqlConnection connection = new(factory.ConnectionString);
        Guid buyerId = await connection.ExecuteScalarAsync<Guid>("SELECT id FROM users.users WHERE email = 'buyer@example.com'");
        using HttpRequestMessage retry = CommerceTestExtensions.OrderRequest(productId, 1, $"race-{token}");
        using HttpResponseMessage placed = await WhileRowIsUncommittedAsync(
            """
            INSERT INTO orders.orders (id, order_number, customer_id, customer_name, customer_email, shipping_street, shipping_city,
                shipping_country, shipping_postal_code, currency, total_amount, status, idempotency_key, created_at_utc, updated_at_utc)
            VALUES (@winner, @number, @buyerId, 'Race', 'buyer@example.com', '1 St', 'City', 'US', '10001', 'USD', 1, 'Cancelled', @key, now(), now())
            """,
            new { winner, number = $"ORD-{token}", buyerId, key = $"race-{token}" },
            () => buyer.SendAsync(retry));
        Assert.Equal(HttpStatusCode.Created, placed.StatusCode);
        Assert.Equal(winner, (await placed.Content.ReadFromJsonAsync<CreatedOrderDto>())!.OrderId);
        await factory.WaitForAsyncProcessingAsync();
    }

    /// <summary>Sends the request while the competing row is inserted but not committed, then commits the row.</summary>
    private async Task<HttpResponseMessage> WhileRowIsUncommittedAsync(string insert, object row, Func<Task<HttpResponseMessage>> send)
    {
        await using NpgsqlConnection connection = new(factory.ConnectionString);
        await connection.OpenAsync();
        await using NpgsqlTransaction competing = await connection.BeginTransactionAsync();
        await connection.ExecuteAsync(insert, row, competing);
        Task<HttpResponseMessage> request = send();

        await using NpgsqlConnection observer = new(factory.ConnectionString);
        for (int i = 0; i < 200 && !await observer.ExecuteScalarAsync<bool>(
            "SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE @pid = ANY(pg_blocking_pids(pid)))",
            new { pid = connection.ProcessID }); i++)
        {
            await Task.Delay(25);
        }

        Assert.False(request.IsCompleted, "The request must wait on the uncommitted unique key.");
        await competing.CommitAsync();
        return await request;
    }

    private static async Task AssertConflictAsync(string code, HttpResponseMessage response)
    {
        using (response)
        {
            Assert.Equal(HttpStatusCode.Conflict, response.StatusCode);
            Assert.Contains(code, await response.Content.ReadAsStringAsync(), StringComparison.Ordinal);
        }
    }

    [Fact]
    public async Task UnreadableRequests_AnswerWithAProblemInsteadOfAServerError()
    {
        using HttpClient client = factory.CreateClient();

        await ExpectAsync(await client.GetAsync("/api/catalog/products?search=a%00b"), 400, "General.Validation");
        await ExpectAsync(await PostLoginAsync("""{"email":"a\u0000@example.com","password":"x"}""", "application/json"), 400, "General.Validation");
        await ExpectAsync(await PostLoginAsync("""{"email":"a@example.com","password":"x\u0000"}""", "application/json"), 400, "Users.InvalidCredentials");
        await ExpectAsync(await PostLoginAsync("{}", "text/plain"), 415, "Request.UnsupportedMediaType");
        await ExpectAsync(await PostLoginAsync("{}", null), 415, "Request.UnsupportedMediaType");

        Task<HttpResponseMessage> PostLoginAsync(string body, string? mediaType)
        {
            ByteArrayContent content = new(System.Text.Encoding.UTF8.GetBytes(body));
            content.Headers.ContentType = mediaType is null ? null : new(mediaType);
            return client.PostAsync("/api/users/login", content);
        }

        static async Task ExpectAsync(HttpResponseMessage response, int status, string title)
        {
            Assert.Equal(status, (int)response.StatusCode);
            Assert.Equal("application/problem+json", response.Content.Headers.ContentType?.MediaType);
            Assert.Equal(title, (await response.Content.ReadFromJsonAsync<System.Text.Json.JsonElement>()).GetProperty("title").GetString());
        }
    }
}
