using System.Data.Common;
using System.Diagnostics;
using System.Net;
using System.Net.Http.Headers;
using System.Net.Http.Json;
using Dapper;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Mvc.Testing;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Messaging;
using Orbit.Modules.Shipments.Application.Shipments.CreateShipmentForOrder;
using Orbit.Common.Application.Paging;
using Orbit.Common.Infrastructure.Outbox;
using Orbit.Modules.Catalog.Application.Categories.GetCategories;
using Orbit.Modules.Inventory.Application.Stock.GetStockItems;
using Orbit.Modules.Orders.Application.Orders.GetOrderById;
using Orbit.Modules.Shipments.Application.Shipments.GetShipments;
using Orbit.Modules.Users.Application.Authentication.LoginUser;
using Orbit.Modules.Users.Application.Users.GetUser;
using Testcontainers.PostgreSql;
using Xunit;

namespace Orbit.IntegrationTests;

public sealed class OrbitWebAppFactory : WebApplicationFactory<Program>, IAsyncLifetime
{
    private readonly PostgreSqlContainer _postgres = new PostgreSqlBuilder("postgres:18-alpine")
        .WithDatabase("orbit_integration_tests")
        .WithUsername("orbit_test")
        .WithPassword("orbit_test_pw")
        .WithCommand("postgres", "-c", "fsync=off", "-c", "synchronous_commit=off", "-c", "full_page_writes=off")
        .Build();

    public string ConnectionString => _postgres.GetConnectionString();

    public async Task InitializeAsync()
    {
        await _postgres.StartAsync();
    }

    protected override void ConfigureWebHost(IWebHostBuilder builder)
    {
        builder.UseEnvironment("Development");
        builder.UseSetting("ConnectionStrings:Database", _postgres.GetConnectionString());
        builder.UseSetting("Database:ApplyMigrationsOnStartup", "true");
        builder.UseSetting("Database:SeedDemoData", "true");
        builder.UseSetting("Authentication:Mode", "LocalJwt");
        builder.UseSetting("OTEL_EXPORTER_OTLP_ENDPOINT", string.Empty);
        builder.UseSetting("Jwt:SecretKey", "integration-tests-super-secret-hs512-jwt-signing-key-at-least-64-bytes-2026!");
        builder.UseSetting("Jwt:Issuer", "orbit-api");
        builder.UseSetting("Jwt:Audience", "orbit-web");
    }

    public async Task WaitForAsyncProcessingAsync(TimeSpan? timeout = null)
    {
        TimeSpan maxWait = timeout ?? TimeSpan.FromSeconds(10);
        Stopwatch sw = Stopwatch.StartNew();

        IDbConnectionFactory dbFactory = Services.GetRequiredService<IDbConnectionFactory>();
        IEventBusDiagnostics busDiagnostics = Services.GetRequiredService<IEventBusDiagnostics>();
        OutboxActivityTracker outboxTracker = Services.GetRequiredService<OutboxActivityTracker>();

        const string pendingOutboxSql =
            """
            SELECT
                (SELECT COUNT(*) FROM users.outbox_messages WHERE processed_on_utc IS NULL) +
                (SELECT COUNT(*) FROM catalog.outbox_messages WHERE processed_on_utc IS NULL) +
                (SELECT COUNT(*) FROM inventory.outbox_messages WHERE processed_on_utc IS NULL) +
                (SELECT COUNT(*) FROM orders.outbox_messages WHERE processed_on_utc IS NULL) +
                (SELECT COUNT(*) FROM shipments.outbox_messages WHERE processed_on_utc IS NULL);
            """;

        while (sw.Elapsed < maxWait)
        {
            await using DbConnection conn = await dbFactory.OpenConnectionAsync();
            long pendingOutbox = await conn.ExecuteScalarAsync<long>(pendingOutboxSql);
            bool busIdle = await busDiagnostics.WaitForIdleAsync(TimeSpan.FromMilliseconds(200));

            if (pendingOutbox == 0 && busIdle && !outboxTracker.IsBusy)
            {
                await Task.Delay(50);
                long recheckOutbox = await conn.ExecuteScalarAsync<long>(pendingOutboxSql);
                if (recheckOutbox == 0 && await busDiagnostics.WaitForIdleAsync(TimeSpan.FromMilliseconds(200)) && !outboxTracker.IsBusy)
                {
                    EventBusDiagnosticsSnapshot snap = busDiagnostics.GetSnapshot();
                    if (snap.DeadLetters.Count > 0)
                    {
                        string dlSummary = string.Join(
                            " | ",
                            snap.DeadLetters.Select(d => $"{d.SubscriptionName}: {d.ErrorMessage}"));
                        throw new InvalidOperationException($"EventBus recorded unexpected dead-letter(s): {dlSummary}");
                    }

                    return;
                }
            }

            await Task.Delay(50);
        }
    }

    public async Task<HttpClient> CreateAuthenticatedClientAsync(string email, string password)
    {
        HttpClient client = CreateClient();
        HttpResponseMessage response = await client.PostAsJsonAsync("/api/users/login", new { email, password });
        response.EnsureSuccessStatusCode();

        AuthTokenResponse? auth = await response.Content.ReadFromJsonAsync<AuthTokenResponse>();
        Assert.NotNull(auth);

        client.DefaultRequestHeaders.Authorization = new AuthenticationHeaderValue("Bearer", auth.AccessToken);
        return client;
    }

    public new async Task DisposeAsync()
    {
        await base.DisposeAsync();
        await _postgres.DisposeAsync();
    }
}

[CollectionDefinition("PostgresIntegration")]
public sealed class PostgresIntegrationCollection : ICollectionFixture<OrbitWebAppFactory>;

[Collection("PostgresIntegration")]
public sealed class PostgresSchemaAndSagaIntegrationTests(OrbitWebAppFactory factory)
{
    [Fact]
    public async Task Database_EnforcesStrictSchemaPerModule_ZeroPublicTables_AndHealthyReadiness()
    {
        using HttpClient client = factory.CreateClient();

        HttpResponseMessage healthResponse = await client.GetAsync("/health");
        Assert.Equal(HttpStatusCode.OK, healthResponse.StatusCode);

        HttpResponseMessage readyResponse = await client.GetAsync("/ready");
        Assert.Equal(HttpStatusCode.OK, readyResponse.StatusCode);
        string readyBody = await readyResponse.Content.ReadAsStringAsync();

        Assert.Contains("schema:users", readyBody, StringComparison.Ordinal);
        Assert.Contains("schema:catalog", readyBody, StringComparison.Ordinal);
        Assert.Contains("schema:inventory", readyBody, StringComparison.Ordinal);
        Assert.Contains("schema:orders", readyBody, StringComparison.Ordinal);
        Assert.Contains("schema:shipments", readyBody, StringComparison.Ordinal);

        IDbConnectionFactory dbFactory = factory.Services.GetRequiredService<IDbConnectionFactory>();
        await using DbConnection connection = await dbFactory.OpenConnectionAsync();

        // 1. Public schema must have ZERO tables
        int publicTableCount = await connection.ExecuteScalarAsync<int>(
            "SELECT COUNT(*)::int FROM information_schema.tables WHERE table_schema = 'public' AND table_type = 'BASE TABLE';");
        Assert.Equal(0, publicTableCount);

        // 2. Every module schema must own its __ef_migrations_history, outbox_messages, and inbox_messages
        string[] requiredSchemas = ["users", "catalog", "inventory", "orders", "shipments"];
        foreach (string schema in requiredSchemas)
        {
            string[] tables = (await connection.QueryAsync<string>(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = @Schema AND table_type = 'BASE TABLE';",
                new { Schema = schema })).ToArray();

            Assert.Contains("__EFMigrationsHistory", tables);
            Assert.Contains("outbox_messages", tables);
            Assert.Contains("outbox_message_consumers", tables);
            Assert.Contains("inbox_messages", tables);
            Assert.Contains("inbox_message_consumers", tables);
        }
    }

    [Fact]
    public async Task EndToEndSaga_CatalogPublish_OrderReserve_ShipmentDispatch_And_ShortageCompensation_WorkAtomically()
    {
        await factory.WaitForAsyncProcessingAsync();

        using HttpClient adminClient = await factory.CreateAuthenticatedClientAsync("admin@orbit.io", "Orbit!Admin123");
        using HttpClient buyerClient = await factory.CreateAuthenticatedClientAsync("buyer@orbit.io", "Orbit!Buyer123");
        using HttpClient warehouseClient = await factory.CreateAuthenticatedClientAsync("warehouse@orbit.io", "Orbit!Warehouse123");

        CategoryResponse[] categories =
            (await adminClient.GetFromJsonAsync<CategoryResponse[]>("/api/catalog/categories"))!;
        Assert.NotEmpty(categories);

        // 1. Create & publish a brand-new SKU with 4 units of initial stock
        string uniqueSku = $"E2E-{Guid.NewGuid().ToString("N")[..6].ToUpperInvariant()}";
        HttpResponseMessage createProdResp = await adminClient.PostAsJsonAsync("/api/catalog/products", new
        {
            categoryId = categories[0].Id,
            sku = uniqueSku,
            name = "E2E Optical Switch",
            description = "Integration test optical switch",
            unitPrice = 1200.00m,
            currency = "USD",
            weightGrams = 4500,
            initialStockQuantity = 4,
            reorderThreshold = 2,
            publishImmediately = true
        });
        Assert.Equal(HttpStatusCode.Created, createProdResp.StatusCode);
        CreatedProductDto createdProduct = (await createProdResp.Content.ReadFromJsonAsync<CreatedProductDto>())!;

        await factory.WaitForAsyncProcessingAsync();

        // Verify Inventory module asynchronously provisioned StockItem in inventory schema
        StockItemResponse stockAfterPublish =
            (await warehouseClient.GetFromJsonAsync<StockItemResponse>($"/api/inventory/stock/{createdProduct.ProductId}"))!;
        Assert.Equal(4, stockAfterPublish.QuantityOnHand);
        Assert.Equal(4, stockAfterPublish.AvailableQuantity);

        // 2. Buyer places an order for 3 units -> Inventory reserves -> Orders confirms + Shipments creates pick-list!
        HttpResponseMessage placeOrderResp = await buyerClient.PostAsJsonAsync("/api/orders", new
        {
            recipientName = "  Taylor at the receiving dock  ",
            shippingStreet = "742 Evergreen Terrace",
            shippingCity = "Austin",
            shippingCountry = "USA",
            shippingPostalCode = "78701",
            items = new[] { new { productId = createdProduct.ProductId, quantity = 3 } }
        });
        Assert.Equal(HttpStatusCode.Created, placeOrderResp.StatusCode);
        CreatedOrderDto placedOrder = (await placeOrderResp.Content.ReadFromJsonAsync<CreatedOrderDto>())!;

        await factory.WaitForAsyncProcessingAsync();

        OrderResponse confirmedOrder =
            (await buyerClient.GetFromJsonAsync<OrderResponse>($"/api/orders/{placedOrder.OrderId}"))!;
        Assert.Equal("Confirmed", confirmedOrder.Status);
        Assert.Equal(3600.00m, confirmedOrder.TotalAmount);
        Assert.Equal("Liam O'Connor", confirmedOrder.CustomerName);

        StockItemResponse stockAfterReserve =
            (await warehouseClient.GetFromJsonAsync<StockItemResponse>($"/api/inventory/stock/{createdProduct.ProductId}"))!;
        Assert.Equal(4, stockAfterReserve.QuantityOnHand);
        Assert.Equal(3, stockAfterReserve.QuantityReserved);
        Assert.Equal(1, stockAfterReserve.AvailableQuantity);

        ShipmentResponse[] shipments =
            (await warehouseClient.GetFromJsonAsync<ShipmentResponse[]>("/api/shipments"))!;
        ShipmentResponse createdShipment = Assert.Single(shipments, s => s.OrderId == placedOrder.OrderId);
        Assert.Equal("Pending", createdShipment.Status);
        Assert.Equal("Taylor at the receiving dock", createdShipment.RecipientName);

        using HttpClient anonymous = factory.CreateClient();
        string otherEmail = $"owner-{Guid.NewGuid():N}@example.test";
        using HttpResponseMessage registered = await anonymous.PostAsJsonAsync("/api/users/register", new
        {
            email = otherEmail, password = "OwnerCheck123!", firstName = "Other", lastName = "Buyer"
        });
        registered.EnsureSuccessStatusCode();
        using HttpClient otherBuyer = await factory.CreateAuthenticatedClientAsync(otherEmail, "OwnerCheck123!");
        Assert.Equal(HttpStatusCode.NotFound, (await otherBuyer.GetAsync($"/api/orders/{placedOrder.OrderId}")).StatusCode);
        Assert.Equal(HttpStatusCode.NotFound, (await otherBuyer.PostAsJsonAsync($"/api/orders/{placedOrder.OrderId}/cancel", new { reason = "Other buyer" })).StatusCode);
        Assert.Equal(HttpStatusCode.NotFound, (await otherBuyer.GetAsync($"/api/shipments/{createdShipment.Id}")).StatusCode);
        Assert.Empty((await otherBuyer.GetFromJsonAsync<ShipmentResponse[]>("/api/shipments"))!);
        Assert.Contains((await buyerClient.GetFromJsonAsync<ShipmentResponse[]>("/api/shipments"))!, shipment => shipment.Id == createdShipment.Id);
        Assert.Equal(HttpStatusCode.OK, (await adminClient.GetAsync($"/api/orders/{placedOrder.OrderId}")).StatusCode);

        // 3. Buyer places a second order for 2 units when only 1 is available -> Saga compensates to StockRejected!
        HttpResponseMessage overOrderResp = await buyerClient.PostAsJsonAsync("/api/orders", new
        {
            recipientName = "Ada Receiving",
            shippingStreet = "742 Evergreen Terrace",
            shippingCity = "Austin",
            shippingCountry = "USA",
            shippingPostalCode = "78701",
            items = new[] { new { productId = createdProduct.ProductId, quantity = 2 } }
        });
        Assert.Equal(HttpStatusCode.Created, overOrderResp.StatusCode);
        CreatedOrderDto overOrder = (await overOrderResp.Content.ReadFromJsonAsync<CreatedOrderDto>())!;

        await factory.WaitForAsyncProcessingAsync();

        OrderResponse rejectedOrder =
            (await buyerClient.GetFromJsonAsync<OrderResponse>($"/api/orders/{overOrder.OrderId}"))!;
        Assert.Equal("StockRejected", rejectedOrder.Status);
        Assert.False(string.IsNullOrWhiteSpace(rejectedOrder.RejectionReason));

        // 4. Warehouse picks, packs, dispatches, and confirms delivery of the winning shipment!
        Assert.Equal(HttpStatusCode.NoContent, (await warehouseClient.PostAsync($"/api/shipments/{createdShipment.Id}/start-picking", null)).StatusCode);
        Assert.Equal(HttpStatusCode.NoContent, (await warehouseClient.PostAsync($"/api/shipments/{createdShipment.Id}/pack", null)).StatusCode);
        Assert.Equal(HttpStatusCode.NoContent, (await warehouseClient.PostAsJsonAsync($"/api/shipments/{createdShipment.Id}/dispatch", new
        {
            carrier = "FedEx Freight",
            trackingCode = "FDX-884210"
        })).StatusCode);

        await factory.WaitForAsyncProcessingAsync();

        OrderResponse shippedOrder =
            (await buyerClient.GetFromJsonAsync<OrderResponse>($"/api/orders/{placedOrder.OrderId}"))!;
        Assert.Equal("Shipped", shippedOrder.Status);
        Assert.Equal("FDX-884210", shippedOrder.TrackingCode);

        StockItemResponse stockAfterDispatch =
            (await warehouseClient.GetFromJsonAsync<StockItemResponse>($"/api/inventory/stock/{createdProduct.ProductId}"))!;
        Assert.Equal(1, stockAfterDispatch.QuantityOnHand);
        Assert.Equal(0, stockAfterDispatch.QuantityReserved);
        Assert.Equal(1, stockAfterDispatch.AvailableQuantity);

        Assert.Equal(HttpStatusCode.NoContent, (await warehouseClient.PostAsync($"/api/shipments/{createdShipment.Id}/deliver", null)).StatusCode);
        await factory.WaitForAsyncProcessingAsync();

        OrderResponse deliveredOrder =
            (await buyerClient.GetFromJsonAsync<OrderResponse>($"/api/orders/{placedOrder.OrderId}"))!;
        Assert.Equal("Delivered", deliveredOrder.Status);
    }

    [Fact]
    public async Task ConcurrentOrdersForLastUnit_GuaranteesExactlyOneConfirmedWinner_AndZeroOverselling()
    {
        await factory.WaitForAsyncProcessingAsync();

        using HttpClient adminClient = await factory.CreateAuthenticatedClientAsync("admin@orbit.io", "Orbit!Admin123");
        using HttpClient buyerClient = await factory.CreateAuthenticatedClientAsync("buyer@orbit.io", "Orbit!Buyer123");

        CategoryResponse[] categories =
            (await adminClient.GetFromJsonAsync<CategoryResponse[]>("/api/catalog/categories"))!;

        string raceSku = $"RACE-{Guid.NewGuid().ToString("N")[..6].ToUpperInvariant()}";
        HttpResponseMessage createResp = await adminClient.PostAsJsonAsync("/api/catalog/products", new
        {
            categoryId = categories[0].Id,
            sku = raceSku,
            name = "Scarce Allocation Accelerator",
            description = "1 unit remaining concurrency proof",
            unitPrice = 9500.00m,
            currency = "USD",
            weightGrams = 3100,
            initialStockQuantity = 1,
            reorderThreshold = 1,
            publishImmediately = true
        });
        createResp.EnsureSuccessStatusCode();
        CreatedProductDto scarceProduct = (await createResp.Content.ReadFromJsonAsync<CreatedProductDto>())!;

        await factory.WaitForAsyncProcessingAsync();

        // Fire 5 concurrent HTTP order requests racing for the single available unit!
        const int contenders = 5;
        Task<HttpResponseMessage>[] tasks = Enumerable.Range(0, contenders)
            .Select(i => buyerClient.PostAsJsonAsync("/api/orders", new
            {
                recipientName = $"Contender {i}",
                shippingStreet = "100 Concurrency Way",
                shippingCity = "Seattle",
                shippingCountry = "USA",
                shippingPostalCode = "98101",
                items = new[] { new { productId = scarceProduct.ProductId, quantity = 1 } }
            }))
            .ToArray();

        HttpResponseMessage[] responses = await Task.WhenAll(tasks);
        Assert.All(responses, r => Assert.Equal(HttpStatusCode.Created, r.StatusCode));

        Guid[] orderIds = await Task.WhenAll(responses.Select(async r =>
        {
            CreatedOrderDto dto = (await r.Content.ReadFromJsonAsync<CreatedOrderDto>())!;
            return dto.OrderId;
        }));

        await factory.WaitForAsyncProcessingAsync(TimeSpan.FromSeconds(15));

        OrderResponse?[] finalOrders = await Task.WhenAll(
            orderIds.Select(id => buyerClient.GetFromJsonAsync<OrderResponse>($"/api/orders/{id}")));

        int confirmedWinners = finalOrders.Count(o => o?.Status == "Confirmed");
        int rejectedLosers = finalOrders.Count(o => o?.Status == "StockRejected");

        Assert.Equal(1, confirmedWinners);
        Assert.Equal(contenders - 1, rejectedLosers);

        StockItemResponse finalStock =
            (await adminClient.GetFromJsonAsync<StockItemResponse>($"/api/inventory/stock/{scarceProduct.ProductId}"))!;
        Assert.Equal(1, finalStock.QuantityOnHand);
        Assert.Equal(1, finalStock.QuantityReserved);
        Assert.Equal(0, finalStock.AvailableQuantity);
    }

    [Fact]
    public async Task OrderCancellation_PublishesToMultipleSubscribers_ReleasingInventoryAndCancellingShipment()
    {
        await factory.WaitForAsyncProcessingAsync();

        using HttpClient adminClient = await factory.CreateAuthenticatedClientAsync("admin@orbit.io", "Orbit!Admin123");
        using HttpClient buyerClient = await factory.CreateAuthenticatedClientAsync("buyer@orbit.io", "Orbit!Buyer123");
        using HttpClient warehouseClient = await factory.CreateAuthenticatedClientAsync("warehouse@orbit.io", "Orbit!Warehouse123");

        CategoryResponse[] categories =
            (await adminClient.GetFromJsonAsync<CategoryResponse[]>("/api/catalog/categories"))!;

        string cancelSku = $"CNCL-{Guid.NewGuid().ToString("N")[..6].ToUpperInvariant()}";
        HttpResponseMessage createResp = await adminClient.PostAsJsonAsync("/api/catalog/products", new
        {
            categoryId = categories[0].Id,
            sku = cancelSku,
            name = "Cancellable Rack PDU",
            description = "Multi-subscriber cancellation verification SKU",
            unitPrice = 620.00m,
            currency = "USD",
            weightGrams = 3800,
            initialStockQuantity = 5,
            reorderThreshold = 2,
            publishImmediately = true
        });
        createResp.EnsureSuccessStatusCode();
        CreatedProductDto product = (await createResp.Content.ReadFromJsonAsync<CreatedProductDto>())!;

        await factory.WaitForAsyncProcessingAsync();

        HttpResponseMessage orderResp = await buyerClient.PostAsJsonAsync("/api/orders", new
        {
            recipientName = "Liam O'Connor",
            shippingStreet = "800 Congress Ave",
            shippingCity = "Austin",
            shippingCountry = "USA",
            shippingPostalCode = "78701",
            items = new[] { new { productId = product.ProductId, quantity = 2 } }
        });
        orderResp.EnsureSuccessStatusCode();
        CreatedOrderDto placed = (await orderResp.Content.ReadFromJsonAsync<CreatedOrderDto>())!;

        await factory.WaitForAsyncProcessingAsync();

        // Confirm stock reserved (3 available) and shipment created (Pending)
        StockItemResponse reservedStock =
            (await warehouseClient.GetFromJsonAsync<StockItemResponse>($"/api/inventory/stock/{product.ProductId}"))!;
        Assert.Equal(2, reservedStock.QuantityReserved);
        Assert.Equal(3, reservedStock.AvailableQuantity);

        ShipmentResponse[] shipmentsBefore =
            (await warehouseClient.GetFromJsonAsync<ShipmentResponse[]>("/api/shipments"))!;
        ShipmentResponse pendingShipment = Assert.Single(shipmentsBefore, s => s.OrderId == placed.OrderId);
        Assert.Equal("Pending", pendingShipment.Status);

        // Cancel order -> OrderCancelledIntegrationEvent routes to BOTH Inventory AND Shipments!
        HttpResponseMessage cancelResp = await buyerClient.PostAsJsonAsync(
            $"/api/orders/{placed.OrderId}/cancel",
            new { reason = "Changed rack power specification" });
        Assert.Equal(HttpStatusCode.NoContent, cancelResp.StatusCode);

        await factory.WaitForAsyncProcessingAsync();

        OrderResponse cancelledOrder =
            (await buyerClient.GetFromJsonAsync<OrderResponse>($"/api/orders/{placed.OrderId}"))!;
        Assert.Equal("Cancelled", cancelledOrder.Status);

        StockItemResponse releasedStock =
            (await warehouseClient.GetFromJsonAsync<StockItemResponse>($"/api/inventory/stock/{product.ProductId}"))!;
        Assert.Equal(0, releasedStock.QuantityReserved);
        Assert.Equal(5, releasedStock.AvailableQuantity);

        ShipmentResponse cancelledShipment =
            (await warehouseClient.GetFromJsonAsync<ShipmentResponse>($"/api/shipments/{pendingShipment.Id}"))!;
        Assert.Equal("Cancelled", cancelledShipment.Status);
    }

    [Fact]
    public async Task ExternalOidcIdentityProvisioning_AutoCreatesLocalUserWithNonGuidSub_AndResolvesAppPermissions()
    {
        await factory.WaitForAsyncProcessingAsync();

        string externalSub = $"clerk|user_{Guid.NewGuid():N}";
        string externalEmail = $"oidc-{Guid.NewGuid().ToString("N")[..6]}@acme.io";

        await using (AsyncServiceScope scope = factory.Services.CreateAsyncScope())
        {
            Orbit.Common.Application.Authorization.IPermissionService permissionService =
                scope.ServiceProvider.GetRequiredService<Orbit.Common.Application.Authorization.IPermissionService>();

            Orbit.Common.Domain.Result<Orbit.Common.Application.Authorization.PermissionsResponse> jitResult =
                await permissionService.GetOrProvisionExternalUserAsync(
                    new Orbit.Common.Application.Authorization.ExternalIdentityInfo(
                        externalSub,
                        externalEmail,
                        "Nadia",
                        "Kowalski"));

            Assert.True(jitResult.IsSuccess);
            Assert.NotEqual(Guid.Empty, jitResult.ValueOrThrow.UserId);
            Assert.Contains("orders:create", jitResult.ValueOrThrow.Permissions);
            Assert.Contains("catalog:read", jitResult.ValueOrThrow.Permissions);

            // Calling a second time is idempotent and returns the exact same internal UserId
            Orbit.Common.Domain.Result<Orbit.Common.Application.Authorization.PermissionsResponse> repeatResult =
                await permissionService.GetUserPermissionsAsync(externalSub);

            Assert.True(repeatResult.IsSuccess);
            Assert.Equal(jitResult.ValueOrThrow.UserId, repeatResult.ValueOrThrow.UserId);
        }

        // Verify UserRegisteredIntegrationEvent propagated to Orders schema (orders.customers)
        await factory.WaitForAsyncProcessingAsync();

        IDbConnectionFactory dbFactory = factory.Services.GetRequiredService<IDbConnectionFactory>();
        await using DbConnection conn = await dbFactory.OpenConnectionAsync();

        int syncedCustomerCount = await conn.ExecuteScalarAsync<int>(
            "SELECT COUNT(*)::int FROM orders.customers WHERE email = @Email;",
            new { Email = externalEmail });
        Assert.Equal(1, syncedCustomerCount);
    }

    [Fact]
    public async Task FailedLegacyOutboxRowRetriesUntilBothConsumersCommit()
    {
        await using DbConnection connection = await factory.Services.GetRequiredService<IDbConnectionFactory>().OpenConnectionAsync();
        Guid id = Guid.NewGuid();
        Guid orderId = Guid.NewGuid();
        string content = System.Text.Json.JsonSerializer.Serialize(new { orderId, orderNumber = "RECOVERY", reason = "Customer request" });
        await connection.ExecuteAsync(
            """
            INSERT INTO orders.outbox_messages (id, type, content, occurred_on_utc, processed_on_utc, error)
            VALUES (@id, 'Orders.OrderCancelledDomainEvent', CAST(@content AS jsonb), now(), now(), 'Historical failed publish')
            """, new { id, content });

        using CancellationTokenSource timeout = new(TimeSpan.FromSeconds(15));
        while (!await connection.ExecuteScalarAsync<bool>(
            "SELECT processed_on_utc IS NOT NULL AND error IS NULL FROM orders.outbox_messages WHERE id = @id", new { id }))
        {
            await Task.Delay(100, timeout.Token);
        }

        int committed = await connection.ExecuteScalarAsync<int>(
            """
            SELECT (SELECT count(*) FROM inventory.inbox_message_consumers WHERE inbox_message_id = @id AND name = 'inventory.order-cancelled') +
                   (SELECT count(*) FROM shipments.inbox_message_consumers WHERE inbox_message_id = @id AND name = 'shipments.order-cancelled')
            """, new { id });
        Assert.Equal(2, committed);
    }

    [Fact]
    public async Task DuplicateDeliveryHonorsHistoricalHandlerNameAndCommitsOneReceipt()
    {
        await using DbConnection connection = await factory.Services.GetRequiredService<IDbConnectionFactory>().OpenConnectionAsync();
        Guid id = Guid.NewGuid();
        Guid orderId = Guid.NewGuid();
        await connection.ExecuteAsync(
            """
            INSERT INTO inventory.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc)
            VALUES (@id, 'OrderCancelledIntegrationEvent', '{}'::jsonb, now(), now());
            INSERT INTO inventory.inbox_message_consumers (inbox_message_id, name)
            VALUES (@id, 'Orbit.Modules.Inventory.Application.OrderCancelledIntegrationEventHandler');
            """, new { id });
        IEventBus bus = factory.Services.GetRequiredService<IEventBus>();
        var cancellation = new Orbit.Modules.Orders.IntegrationEvents.OrderCancelledIntegrationEvent(id, DateTime.UtcNow, orderId, "LEGACY", "Cancelled");
        await Task.WhenAll(bus.PublishAsync(cancellation), bus.PublishAsync(cancellation));

        Assert.Equal(0, await connection.ExecuteScalarAsync<int>("SELECT count(*) FROM inventory.cancelled_orders WHERE order_id = @orderId", new { orderId }));
        Assert.Equal(1, await connection.ExecuteScalarAsync<int>("SELECT count(*) FROM shipments.inbox_message_consumers WHERE inbox_message_id = @id AND name = 'shipments.order-cancelled'", new { id }));
        Assert.Equal(1, await connection.ExecuteScalarAsync<int>("SELECT count(*) FROM shipments.cancelled_orders WHERE order_id = @orderId", new { orderId }));
    }

    [Fact]
    public async Task PriorCancellationPreventsLateReservationAndShipmentCreation()
    {
        IEventBus bus = factory.Services.GetRequiredService<IEventBus>();
        Guid orderId = Guid.NewGuid();
        DateTime now = DateTime.UtcNow;
        await bus.PublishAsync(new Orbit.Modules.Orders.IntegrationEvents.OrderCancelledIntegrationEvent(
            Guid.NewGuid(), now, orderId, "EARLY", "Cancelled before reservation"));
        await bus.PublishAsync(new Orbit.Modules.Orders.IntegrationEvents.OrderPlacedIntegrationEvent(
            Guid.NewGuid(), now, orderId, "EARLY", Guid.NewGuid(), "Buyer", "buyer@example.test",
            "Street", "City", "Country", "123", []));
        await using AsyncServiceScope scope = factory.Services.CreateAsyncScope();
        var createShipment = scope.ServiceProvider.GetRequiredService<ICommandHandler<CreateShipmentForOrderCommand, Guid>>();
        Assert.True((await createShipment.Handle(
            new CreateShipmentForOrderCommand(orderId, "EARLY", "Buyer", "Street", "City", "Country", "123", []))).IsSuccess);

        await using DbConnection connection = await factory.Services.GetRequiredService<IDbConnectionFactory>().OpenConnectionAsync();
        int created = await connection.ExecuteScalarAsync<int>(
            """
            SELECT (SELECT count(*) FROM inventory.stock_reservations WHERE order_id = @orderId) +
                   (SELECT count(*) FROM shipments.shipments WHERE order_id = @orderId)
            """, new { orderId });
        Assert.Equal(0, created);
    }

    private sealed record CreatedProductDto(Guid ProductId);

    private sealed record CreatedOrderDto(Guid OrderId);
}
