using System.Data.Common;
using System.Net;
using System.Net.Http.Json;
using System.Security.Claims;
using System.Text.Json;
using Dapper;
using Microsoft.AspNetCore.Authentication;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Mvc.Testing;
using Microsoft.Extensions.DependencyInjection;
using Orbit.Common.Application.Authorization;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Application.Paging;
using Orbit.Common.Domain;
using Orbit.Modules.Catalog.Application.Categories.GetCategories;
using Orbit.Modules.Catalog.Application.Products.GetProductById;
using Orbit.Modules.Inventory.Application.Movements.GetStockMovements;
using Orbit.Modules.Inventory.Application.Reservations.CommitDispatchedStock;
using Orbit.Modules.Inventory.Application.Reservations.ReleaseOrderStock;
using Orbit.Modules.Inventory.Application.Reservations.ReserveOrderStock;
using Orbit.Modules.Inventory.Application.Stock.GetStockItems;
using Orbit.Modules.Inventory.Application.Stock.MarkStockDiscontinued;
using Orbit.Modules.Inventory.Application.Stock.ProvisionStockItem;
using Orbit.Modules.Orders.Application.Customers.UpdateCustomerProfile;
using Orbit.Modules.Orders.Application.Customers.UpsertCustomer;
using Orbit.Modules.Orders.Application.Orders.ConfirmOrderStock;
using Orbit.Modules.Orders.Application.Orders.GetOrderById;
using Orbit.Modules.Orders.Application.Orders.GetOrdersOverview;
using Orbit.Modules.Orders.Application.Orders.MarkOrderDelivered;
using Orbit.Modules.Orders.Application.Orders.MarkOrderShipped;
using Orbit.Modules.Orders.Application.Orders.PlaceOrder;
using Orbit.Modules.Orders.Application.Orders.RejectOrderStock;
using Orbit.Modules.Shipments.Application.Shipments.CancelShipmentByOrder;
using Orbit.Modules.Shipments.Application.Shipments.CreateShipmentForOrder;
using Orbit.Modules.Shipments.Application.Shipments.GetShipments;
using Orbit.Modules.Shipments.Domain.Shipments;
using Orbit.Modules.Users.Application.Authentication.LoginUser;
using Orbit.Modules.Users.Application.Authentication.ProvisionExternalUser;
using Orbit.Modules.Users.Application.Authentication.RegisterUser;
using Orbit.Modules.Users.Application.Users.GetUser;
using Orbit.Modules.Users.Application.Users.GetUserPermissions;
using Orbit.Modules.Users.Application.Users.UpdateUserProfile;
using Orbit.Modules.Users.Domain.Abstractions;
using Orbit.Modules.Users.Domain.Users;
using Xunit;

namespace Orbit.IntegrationTests;

[Collection("PostgresIntegration")]
public sealed class FullApiAndWorkflowCoverageTests(OrbitWebAppFactory factory)
{
    [Fact]
    public async Task SystemEndpoints_ReturnArchitectureDemoPersonasAndEnforceRbacOnDeadLetterReplay()
    {
        await factory.WaitForAsyncProcessingAsync();

        using HttpClient anonClient = factory.CreateClient();
        using HttpClient adminClient = await factory.CreateAuthenticatedClientAsync("admin@orbit.io", "Orbit!Admin123");
        using HttpClient buyerClient = await factory.CreateAuthenticatedClientAsync("buyer@orbit.io", "Orbit!Buyer123");

        HttpResponseMessage archResp = await anonClient.GetAsync("/api/system/architecture");
        Assert.Equal(HttpStatusCode.OK, archResp.StatusCode);
        string archJson = await archResp.Content.ReadAsStringAsync();
        Assert.Contains("Orbit Modular Monolith", archJson, StringComparison.Ordinal);
        Assert.Contains("LocalJwt", archJson, StringComparison.Ordinal);

        HttpResponseMessage personasResp = await anonClient.GetAsync("/api/system/demo-personas");
        Assert.Equal(HttpStatusCode.OK, personasResp.StatusCode);
        string personasJson = await personasResp.Content.ReadAsStringAsync();
        Assert.Contains("admin@orbit.io", personasJson, StringComparison.Ordinal);

        // Buyer lacks system:read -> 403 Forbidden
        HttpResponseMessage forbiddenReplay = await buyerClient.PostAsync(
            $"/api/system/event-bus/dead-letters/{Guid.NewGuid()}/replay",
            null);
        Assert.Equal(HttpStatusCode.Forbidden, forbiddenReplay.StatusCode);

        // Admin replaying non-existent dead-letter -> 404 NotFound
        HttpResponseMessage missingReplay = await adminClient.PostAsync(
            $"/api/system/event-bus/dead-letters/{Guid.NewGuid()}/replay",
            null);
        Assert.Equal(HttpStatusCode.NotFound, missingReplay.StatusCode);
    }

    [Fact]
    public async Task UsersEndpointsAndHandlers_CoverRegistrationLoginProfileRolesDeactivationAndExternalLinking()
    {
        await factory.WaitForAsyncProcessingAsync();

        using HttpClient anonClient = factory.CreateClient();
        using HttpClient adminClient = await factory.CreateAuthenticatedClientAsync("admin@orbit.io", "Orbit!Admin123");

        // 1. Register validation failure (400 with ValidationError)
        HttpResponseMessage invalidReg = await anonClient.PostAsJsonAsync("/api/users/register", new
        {
            email = "not-an-email",
            password = "short",
            firstName = "",
            lastName = ""
        });
        Assert.Equal(HttpStatusCode.BadRequest, invalidReg.StatusCode);
        string invalidRegBody = await invalidReg.Content.ReadAsStringAsync();
        Assert.Contains("General.Validation", invalidRegBody, StringComparison.Ordinal);

        // 2. Register valid user
        string uniqueEmail = $"user-{Guid.NewGuid():N}@orbit.test";
        HttpResponseMessage regResp = await anonClient.PostAsJsonAsync("/api/users/register", new
        {
            email = uniqueEmail,
            password = "Orbit!UserPass123",
            firstName = "Initial",
            lastName = "Buyer"
        });
        Assert.Equal(HttpStatusCode.Created, regResp.StatusCode);
        CreatedUserDto createdUser = (await regResp.Content.ReadFromJsonAsync<CreatedUserDto>())!;

        // 3. Duplicate registration -> 409 Conflict
        HttpResponseMessage dupReg = await anonClient.PostAsJsonAsync("/api/users/register", new
        {
            email = uniqueEmail,
            password = "Orbit!UserPass123",
            firstName = "Initial",
            lastName = "Buyer"
        });
        Assert.Equal(HttpStatusCode.Conflict, dupReg.StatusCode);

        await factory.WaitForAsyncProcessingAsync();

        // 4. Login failures (wrong password, unknown email, validation error)
        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await anonClient.PostAsJsonAsync("/api/users/login", new { email = uniqueEmail, password = "Wrong!Password1" })).StatusCode);
        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await anonClient.PostAsJsonAsync("/api/users/login", new { email = "ghost@orbit.test", password = "Wrong!Password1" })).StatusCode);
        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await anonClient.PostAsJsonAsync("/api/users/login", new { email = "bad", password = "" })).StatusCode);

        // 5. Authenticate as new user -> GET /me, PUT /me/profile, forbidden GET /api/users
        using HttpClient userClient = await factory.CreateAuthenticatedClientAsync(uniqueEmail, "Orbit!UserPass123");

        UserResponse me = (await userClient.GetFromJsonAsync<UserResponse>("/api/users/me"))!;
        Assert.Equal(createdUser.UserId, me.Id);
        Assert.Equal("Initial", me.FirstName);

        Assert.Equal(HttpStatusCode.Unauthorized, (await anonClient.GetAsync("/api/users/me")).StatusCode);
        Assert.Equal(HttpStatusCode.Forbidden, (await userClient.GetAsync("/api/users")).StatusCode);

        // Profile validation error (400)
        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await userClient.PutAsJsonAsync("/api/users/me/profile", new { firstName = "", lastName = "Updated" })).StatusCode);

        // Profile update -> triggers UserProfileUpdatedIntegrationEvent -> updates orders.customers!
        Assert.Equal(
            HttpStatusCode.NoContent,
            (await userClient.PutAsJsonAsync("/api/users/me/profile", new { firstName = "Updated", lastName = "Name" })).StatusCode);

        await factory.WaitForAsyncProcessingAsync();

        IDbConnectionFactory dbFactory = factory.Services.GetRequiredService<IDbConnectionFactory>();
        await using (DbConnection conn = await dbFactory.OpenConnectionAsync())
        {
            string? syncedFirstName = await conn.ExecuteScalarAsync<string?>(
                "SELECT first_name FROM orders.customers WHERE id = @Id;",
                new { Id = createdUser.UserId });
            Assert.Equal("Updated", syncedFirstName);
        }

        // 6. Admin lists all users and updates user role (valid + invalid role + unknown user + validation error)
        UserResponse[] allUsers = (await adminClient.GetFromJsonAsync<UserResponse[]>("/api/users"))!;
        Assert.Contains(allUsers, u => u.Id == createdUser.UserId);

        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await adminClient.PutAsJsonAsync($"/api/users/{createdUser.UserId}/role", new { roleName = "NonExistentRole" })).StatusCode);
        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await adminClient.PutAsJsonAsync($"/api/users/{createdUser.UserId}/role", new { roleName = "" })).StatusCode);
        Assert.Equal(
            HttpStatusCode.NotFound,
            (await adminClient.PutAsJsonAsync($"/api/users/{Guid.NewGuid()}/role", new { roleName = "Admin" })).StatusCode);
        Assert.Equal(
            HttpStatusCode.NoContent,
            (await adminClient.PutAsJsonAsync($"/api/users/{createdUser.UserId}/role", new { roleName = "WarehouseOperator" })).StatusCode);

        // 7. Scoped handler edge cases: invalid role registration, unknown user query, unknown permissions,
        //    external identity linking by existing email, idempotent external identity lookup, deactivated login
        await using AsyncServiceScope scope = factory.Services.CreateAsyncScope();
        ICommandHandler<RegisterUserCommand, Guid> registerHandler =
            scope.ServiceProvider.GetRequiredService<ICommandHandler<RegisterUserCommand, Guid>>();
        Result<Guid> badRoleReg = await registerHandler.Handle(
            new RegisterUserCommand($"badrole-{Guid.NewGuid():N}@orbit.test", "Orbit!Pass123", "A", "B", "InvalidRole"));
        Assert.True(badRoleReg.IsFailure);

        IQueryHandler<GetUserQuery, UserResponse> getUserHandler =
            scope.ServiceProvider.GetRequiredService<IQueryHandler<GetUserQuery, UserResponse>>();
        Assert.True((await getUserHandler.Handle(new GetUserQuery(Guid.NewGuid()))).IsFailure);

        IQueryHandler<GetUserPermissionsQuery, PermissionsResponse> getPermsHandler =
            scope.ServiceProvider.GetRequiredService<IQueryHandler<GetUserPermissionsQuery, PermissionsResponse>>();
        Assert.True((await getPermsHandler.Handle(new GetUserPermissionsQuery("missing|sub"))).IsFailure);

        // A matching email never transfers an existing local account to a new OIDC subject.
        ICommandHandler<ProvisionExternalUserCommand, Guid> provisionHandler =
            scope.ServiceProvider.GetRequiredService<ICommandHandler<ProvisionExternalUserCommand, Guid>>();
        string linkedSub = $"auth0|linked-{Guid.NewGuid():N}";
        Result<Guid> linkedRes = await provisionHandler.Handle(
            new ProvisionExternalUserCommand(linkedSub, uniqueEmail, "Updated", "Name"));
        Assert.True(linkedRes.IsFailure);
        Assert.Equal(UserErrors.EmailAlreadyInUse, linkedRes.Error);

        Result<Guid> repeatRes = await provisionHandler.Handle(
            new ProvisionExternalUserCommand(linkedSub, uniqueEmail, "Updated", "Name"));
        Assert.True(repeatRes.IsFailure);
        Assert.Equal(UserErrors.EmailAlreadyInUse, repeatRes.Error);
        Assert.True((await getPermsHandler.Handle(new GetUserPermissionsQuery(linkedSub))).IsFailure);

        // Deactivate user and verify LoginUserCommand returns UserErrors.Deactivated
        IUserRepository userRepo = scope.ServiceProvider.GetRequiredService<IUserRepository>();
        IUsersUnitOfWork usersUow = scope.ServiceProvider.GetRequiredService<IUsersUnitOfWork>();
        User? tracked = await userRepo.GetByIdAsync(createdUser.UserId);
        Assert.NotNull(tracked);
        tracked.Deactivate();
        await usersUow.SaveChangesAsync();

        ICommandHandler<LoginUserCommand, AuthTokenResponse> loginHandler =
            scope.ServiceProvider.GetRequiredService<ICommandHandler<LoginUserCommand, AuthTokenResponse>>();
        Result<AuthTokenResponse> deactivatedLogin = await loginHandler.Handle(
            new LoginUserCommand(uniqueEmail, "Orbit!UserPass123"));
        Assert.True(deactivatedLogin.IsFailure);
        Assert.Equal("Users.Deactivated", deactivatedLogin.Error.Code);

        // UpdateProfile on missing user returns NotFound
        ICommandHandler<UpdateUserProfileCommand> updateProfileHandler =
            scope.ServiceProvider.GetRequiredService<ICommandHandler<UpdateUserProfileCommand>>();
        Assert.True((await updateProfileHandler.Handle(new UpdateUserProfileCommand(Guid.NewGuid(), "X", "Y"))).IsFailure);
    }

    [Fact]
    public async Task CatalogAndInventoryEndpoints_CoverFullLifecycleSearchRestockAdjustAndErrorPaths()
    {
        await factory.WaitForAsyncProcessingAsync();

        using HttpClient catalogClient = await factory.CreateAuthenticatedClientAsync("catalog@orbit.io", "Orbit!Catalog123");
        using HttpClient warehouseClient = await factory.CreateAuthenticatedClientAsync("warehouse@orbit.io", "Orbit!Warehouse123");

        // 1. Category creation (valid, duplicate slug, invalid slug)
        string slug = $"cat-{Guid.NewGuid().ToString("N")[..6]}";
        HttpResponseMessage createCatResp = await catalogClient.PostAsJsonAsync("/api/catalog/categories", new
        {
            slug,
            name = "Thermal Cooling",
            description = "Liquid cooling manifolds"
        });
        Assert.Equal(HttpStatusCode.Created, createCatResp.StatusCode);
        CreatedCategoryDto category = (await createCatResp.Content.ReadFromJsonAsync<CreatedCategoryDto>())!;

        Assert.Equal(
            HttpStatusCode.Conflict,
            (await catalogClient.PostAsJsonAsync("/api/catalog/categories", new { slug, name = "Dup", description = "" })).StatusCode);
        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await catalogClient.PostAsJsonAsync("/api/catalog/categories", new { slug = "bad slug!", name = "", description = "" })).StatusCode);

        // 2. Product creation errors: missing category (404), validation error (400)
        Assert.Equal(
            HttpStatusCode.NotFound,
            (await catalogClient.PostAsJsonAsync("/api/catalog/products", new
            {
                categoryId = Guid.NewGuid(),
                sku = "MISS-CAT-1",
                name = "Orphan",
                description = "Desc",
                unitPrice = 100m,
                currency = "USD",
                weightGrams = 500,
                initialStockQuantity = 5,
                reorderThreshold = 2,
                publishImmediately = false
            })).StatusCode);

        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await catalogClient.PostAsJsonAsync("/api/catalog/products", new
            {
                categoryId = category.CategoryId,
                sku = "bad sku!",
                name = "",
                description = "",
                unitPrice = 0m,
                currency = "US",
                weightGrams = 0,
                initialStockQuantity = -1,
                reorderThreshold = -1,
                publishImmediately = false
            })).StatusCode);

        // 3. Create Draft product -> verify duplicate SKU fails (409) -> GET by id -> SearchProducts
        string sku = $"COOL-{Guid.NewGuid().ToString("N")[..6].ToUpperInvariant()}";
        HttpResponseMessage draftResp = await catalogClient.PostAsJsonAsync("/api/catalog/products", new
        {
            categoryId = category.CategoryId,
            sku,
            name = "Rack Manifold 2U",
            description = "Draft cooling manifold",
            unitPrice = 450.00m,
            currency = "USD",
            weightGrams = 2200,
            initialStockQuantity = 6,
            reorderThreshold = 2,
            publishImmediately = false
        });
        Assert.Equal(HttpStatusCode.Created, draftResp.StatusCode);
        CreatedProductDto product = (await draftResp.Content.ReadFromJsonAsync<CreatedProductDto>())!;

        Assert.Equal(
            HttpStatusCode.Conflict,
            (await catalogClient.PostAsJsonAsync("/api/catalog/products", new
            {
                categoryId = category.CategoryId,
                sku,
                name = "Duplicate SKU",
                description = "Dup",
                unitPrice = 450.00m,
                currency = "USD",
                weightGrams = 2200,
                initialStockQuantity = 1,
                reorderThreshold = 1,
                publishImmediately = false
            })).StatusCode);

        ProductResponse fetched = (await catalogClient.GetFromJsonAsync<ProductResponse>($"/api/catalog/products/{product.ProductId}"))!;
        Assert.Equal("Draft", fetched.Status);

        Assert.Equal(HttpStatusCode.NotFound, (await catalogClient.GetAsync($"/api/catalog/products/{Guid.NewGuid()}")).StatusCode);

        PagedList<ProductResponse> searched = (await catalogClient.GetFromJsonAsync<PagedList<ProductResponse>>(
            $"/api/catalog/products?search={sku}&categoryId={category.CategoryId}&status=Draft&page=1&pageSize=10"))!;
        Assert.Single(searched.Items);

        // 4. Publish draft product -> already published fails (409) -> unknown publish fails (404)
        Assert.Equal(HttpStatusCode.NoContent, (await catalogClient.PostAsync($"/api/catalog/products/{product.ProductId}/publish", null)).StatusCode);
        Assert.Equal(HttpStatusCode.Conflict, (await catalogClient.PostAsync($"/api/catalog/products/{product.ProductId}/publish", null)).StatusCode);
        Assert.Equal(HttpStatusCode.NotFound, (await catalogClient.PostAsync($"/api/catalog/products/{Guid.NewGuid()}/publish", null)).StatusCode);

        await factory.WaitForAsyncProcessingAsync();

        // 5. Update details & price on active product (valid + 404 + 400 validation)
        Assert.Equal(
            HttpStatusCode.NoContent,
            (await catalogClient.PutAsJsonAsync($"/api/catalog/products/{product.ProductId}", new
            {
                name = "Rack Manifold 2U Pro",
                description = "Upgraded stainless manifold",
                weightGrams = 2400
            })).StatusCode);
        Assert.Equal(
            HttpStatusCode.NotFound,
            (await catalogClient.PutAsJsonAsync($"/api/catalog/products/{Guid.NewGuid()}", new { name = "X", description = "Y", weightGrams = 10 })).StatusCode);
        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await catalogClient.PutAsJsonAsync($"/api/catalog/products/{product.ProductId}", new { name = "", description = "Y", weightGrams = 0 })).StatusCode);

        Assert.Equal(
            HttpStatusCode.NoContent,
            (await catalogClient.PutAsJsonAsync($"/api/catalog/products/{product.ProductId}/price", new { unitPrice = 495.00m })).StatusCode);
        Assert.Equal(
            HttpStatusCode.NotFound,
            (await catalogClient.PutAsJsonAsync($"/api/catalog/products/{Guid.NewGuid()}/price", new { unitPrice = 495.00m })).StatusCode);
        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await catalogClient.PutAsJsonAsync($"/api/catalog/products/{product.ProductId}/price", new { unitPrice = 0m })).StatusCode);

        await factory.WaitForAsyncProcessingAsync();

        // 6. Inventory queries, restock, adjust (including low-stock detection), movements, and error paths
        StockItemResponse[] allStock = (await warehouseClient.GetFromJsonAsync<StockItemResponse[]>("/api/inventory/stock"))!;
        Assert.Contains(allStock, s => s.ProductId == product.ProductId);

        StockItemResponse[] lowStock = (await warehouseClient.GetFromJsonAsync<StockItemResponse[]>("/api/inventory/stock?lowStockOnly=true"))!;
        Assert.NotNull(lowStock);

        Assert.Equal(HttpStatusCode.NotFound, (await warehouseClient.GetAsync($"/api/inventory/stock/{Guid.NewGuid()}")).StatusCode);

        // Restock valid + 404 + 400
        Assert.Equal(
            HttpStatusCode.NoContent,
            (await warehouseClient.PostAsJsonAsync($"/api/inventory/stock/{product.ProductId}/restock", new { quantity = 4, reference = "PO-1001" })).StatusCode);
        Assert.Equal(
            HttpStatusCode.NotFound,
            (await warehouseClient.PostAsJsonAsync($"/api/inventory/stock/{Guid.NewGuid()}/restock", new { quantity = 4, reference = "PO-1002" })).StatusCode);
        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await warehouseClient.PostAsJsonAsync($"/api/inventory/stock/{product.ProductId}/restock", new { quantity = 0, reference = "PO-0" })).StatusCode);

        // Adjust valid (triggers low-stock event) + negative-on-hand error + 404 + 400
        Assert.Equal(
            HttpStatusCode.NoContent,
            (await warehouseClient.PutAsJsonAsync($"/api/inventory/stock/{product.ProductId}/adjust", new
            {
                quantityDelta = -8,
                reorderThreshold = 3,
                reason = "Cycle count shrinkage"
            })).StatusCode);
        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await warehouseClient.PutAsJsonAsync($"/api/inventory/stock/{product.ProductId}/adjust", new
            {
                quantityDelta = -500,
                reorderThreshold = (int?)null,
                reason = "Too negative"
            })).StatusCode);
        Assert.Equal(
            HttpStatusCode.NotFound,
            (await warehouseClient.PutAsJsonAsync($"/api/inventory/stock/{Guid.NewGuid()}/adjust", new
            {
                quantityDelta = 1,
                reorderThreshold = (int?)null,
                reason = "Missing"
            })).StatusCode);
        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await warehouseClient.PutAsJsonAsync($"/api/inventory/stock/{product.ProductId}/adjust", new
            {
                quantityDelta = 1,
                reorderThreshold = (int?)null,
                reason = ""
            })).StatusCode);

        await factory.WaitForAsyncProcessingAsync();

        StockMovementResponse[] movements = (await warehouseClient.GetFromJsonAsync<StockMovementResponse[]>(
            $"/api/inventory/movements?productId={product.ProductId}&limit=20"))!;
        Assert.True(movements.Length >= 3);

        // 7. Discontinue product -> async ProductDiscontinuedIntegrationEvent marks stock discontinued -> restock rejected
        Assert.Equal(HttpStatusCode.NoContent, (await catalogClient.PostAsync($"/api/catalog/products/{product.ProductId}/discontinue", null)).StatusCode);
        Assert.Equal(HttpStatusCode.BadRequest, (await catalogClient.PostAsync($"/api/catalog/products/{product.ProductId}/discontinue", null)).StatusCode);
        Assert.Equal(HttpStatusCode.NotFound, (await catalogClient.PostAsync($"/api/catalog/products/{Guid.NewGuid()}/discontinue", null)).StatusCode);

        // Modifying discontinued product details/price fails
        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await catalogClient.PutAsJsonAsync($"/api/catalog/products/{product.ProductId}", new { name = "X", description = "Y", weightGrams = 10 })).StatusCode);
        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await catalogClient.PutAsJsonAsync($"/api/catalog/products/{product.ProductId}/price", new { unitPrice = 500m })).StatusCode);

        await factory.WaitForAsyncProcessingAsync();

        StockItemResponse discontinuedStock =
            (await warehouseClient.GetFromJsonAsync<StockItemResponse>($"/api/inventory/stock/{product.ProductId}"))!;
        Assert.True(discontinuedStock.IsDiscontinued);

        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await warehouseClient.PostAsJsonAsync($"/api/inventory/stock/{product.ProductId}/restock", new { quantity = 5, reference = "Late" })).StatusCode);

        // 8. Scoped Inventory handler idempotency & edge cases
        await using AsyncServiceScope scope = factory.Services.CreateAsyncScope();
        ICommandHandler<ProvisionStockItemCommand> provisionStock =
            scope.ServiceProvider.GetRequiredService<ICommandHandler<ProvisionStockItemCommand>>();
        Assert.True((await provisionStock.Handle(new ProvisionStockItemCommand(product.ProductId, sku, "Dup", 1, 1))).IsSuccess);

        ICommandHandler<MarkStockDiscontinuedCommand> discontinueStock =
            scope.ServiceProvider.GetRequiredService<ICommandHandler<MarkStockDiscontinuedCommand>>();
        Assert.True((await discontinueStock.Handle(new MarkStockDiscontinuedCommand(Guid.NewGuid()))).IsSuccess);

        ICommandHandler<ReleaseOrderStockCommand> releaseStock =
            scope.ServiceProvider.GetRequiredService<ICommandHandler<ReleaseOrderStockCommand>>();
        Assert.True((await releaseStock.Handle(new ReleaseOrderStockCommand(Guid.NewGuid(), "ORB-NONE"))).IsSuccess);

        ICommandHandler<CommitDispatchedStockCommand> commitStock =
            scope.ServiceProvider.GetRequiredService<ICommandHandler<CommitDispatchedStockCommand>>();
        Assert.True((await commitStock.Handle(new CommitDispatchedStockCommand(Guid.NewGuid(), "SHP-NONE"))).IsSuccess);

        // ReserveOrderStockCommand with an unprovisioned SKU rejects cleanly, and duplicate orderId is idempotent
        Guid unprovisionedOrderId = Guid.NewGuid();
        ICommandHandler<ReserveOrderStockCommand> reserveStock =
            scope.ServiceProvider.GetRequiredService<ICommandHandler<ReserveOrderStockCommand>>();
        ReserveOrderStockCommand reserveCmd = new(
            unprovisionedOrderId,
            "ORB-UNPROV",
            "Test",
            "1 St",
            "Austin",
            "USA",
            "78701",
            [new ReserveOrderStockLine(Guid.NewGuid(), "MISSING-SKU", "Missing", 1)]);
        Assert.True((await reserveStock.Handle(reserveCmd)).IsSuccess);
        Assert.True((await reserveStock.Handle(reserveCmd)).IsSuccess);
    }

    [Fact]
    public async Task OrdersAndShipmentsEndpoints_CoverQueriesOverviewMixedCurrenciesErrorsAndIdempotency()
    {
        await factory.WaitForAsyncProcessingAsync();

        using HttpClient adminClient = await factory.CreateAuthenticatedClientAsync("admin@orbit.io", "Orbit!Admin123");
        using HttpClient buyerClient = await factory.CreateAuthenticatedClientAsync("buyer@orbit.io", "Orbit!Buyer123");
        using HttpClient warehouseClient = await factory.CreateAuthenticatedClientAsync("warehouse@orbit.io", "Orbit!Warehouse123");

        CategoryResponse[] categories = (await adminClient.GetFromJsonAsync<CategoryResponse[]>("/api/catalog/categories"))!;

        // Create two active products in different currencies (USD & EUR) to test mixed-currency rejection
        HttpResponseMessage usdResp = await adminClient.PostAsJsonAsync("/api/catalog/products", new
        {
            categoryId = categories[0].Id,
            sku = $"USD-{Guid.NewGuid().ToString("N")[..6].ToUpperInvariant()}",
            name = "USD Rack Unit",
            description = "USD priced",
            unitPrice = 200m,
            currency = "USD",
            weightGrams = 1000,
            initialStockQuantity = 10,
            reorderThreshold = 2,
            publishImmediately = true
        });
        CreatedProductDto usdProduct = (await usdResp.Content.ReadFromJsonAsync<CreatedProductDto>())!;

        HttpResponseMessage eurResp = await adminClient.PostAsJsonAsync("/api/catalog/products", new
        {
            categoryId = categories[0].Id,
            sku = $"EUR-{Guid.NewGuid().ToString("N")[..6].ToUpperInvariant()}",
            name = "EUR Rack Unit",
            description = "EUR priced",
            unitPrice = 180m,
            currency = "EUR",
            weightGrams = 1000,
            initialStockQuantity = 10,
            reorderThreshold = 2,
            publishImmediately = true
        });
        CreatedProductDto eurProduct = (await eurResp.Content.ReadFromJsonAsync<CreatedProductDto>())!;

        await factory.WaitForAsyncProcessingAsync();

        // 1. PlaceOrder error paths: validation error, unavailable product, mixed currencies
        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await buyerClient.PostAsJsonAsync("/api/orders", new
            {
                recipientName = "Buyer",
                shippingStreet = "",
                shippingCity = "",
                shippingCountry = "",
                shippingPostalCode = "",
                items = Array.Empty<object>()
            })).StatusCode);

        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await buyerClient.PostAsJsonAsync("/api/orders", new
            {
                recipientName = "Buyer",
                shippingStreet = "1 Main St",
                shippingCity = "Austin",
                shippingCountry = "USA",
                shippingPostalCode = "78701",
                items = new[] { new { productId = Guid.NewGuid(), quantity = 1 } }
            })).StatusCode);

        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await buyerClient.PostAsJsonAsync("/api/orders", new
            {
                recipientName = "Buyer",
                shippingStreet = "1 Main St",
                shippingCity = "Austin",
                shippingCountry = "USA",
                shippingPostalCode = "78701",
                items = new[]
                {
                    new { productId = usdProduct.ProductId, quantity = 1 },
                    new { productId = eurProduct.ProductId, quantity = 1 }
                }
            })).StatusCode);

        // 2. Valid order with duplicate lines consolidated -> 201 Created
        HttpResponseMessage placeResp = await buyerClient.PostAsJsonAsync("/api/orders", new
        {
            recipientName = "Buyer Consolidation",
            shippingStreet = "100 Main St",
            shippingCity = "Austin",
            shippingCountry = "USA",
            shippingPostalCode = "78701",
            items = new[]
            {
                new { productId = usdProduct.ProductId, quantity = 1 },
                new { productId = usdProduct.ProductId, quantity = 2 }
            }
        });
        Assert.Equal(HttpStatusCode.Created, placeResp.StatusCode);
        CreatedOrderDto placed = (await placeResp.Content.ReadFromJsonAsync<CreatedOrderDto>())!;

        await factory.WaitForAsyncProcessingAsync();

        // 3. Orders queries: GET /api/orders (admin all, admin mineOnly, buyer auto-scoped, empty status), overview, 404 by id
        PagedList<OrderResponse> adminOrders = (await adminClient.GetFromJsonAsync<PagedList<OrderResponse>>("/api/orders?page=1&pageSize=10"))!;
        Assert.NotEmpty(adminOrders.Items);

        PagedList<OrderResponse> adminMine = (await adminClient.GetFromJsonAsync<PagedList<OrderResponse>>("/api/orders?mineOnly=true"))!;
        Assert.NotNull(adminMine);

        PagedList<OrderResponse> buyerOrders = (await buyerClient.GetFromJsonAsync<PagedList<OrderResponse>>("/api/orders?status=Confirmed"))!;
        Assert.Contains(buyerOrders.Items, o => o.Id == placed.OrderId);

        PagedList<OrderResponse> emptyOrders = (await adminClient.GetFromJsonAsync<PagedList<OrderResponse>>("/api/orders?status=NoSuchStatus"))!;
        Assert.Empty(emptyOrders.Items);

        OrdersOverviewResponse overview = (await adminClient.GetFromJsonAsync<OrdersOverviewResponse>("/api/orders/overview"))!;
        Assert.True(overview.TotalOrders >= 1);

        Assert.Equal(HttpStatusCode.NotFound, (await buyerClient.GetAsync($"/api/orders/{Guid.NewGuid()}")).StatusCode);

        // Cancel unknown order -> 404
        Assert.Equal(
            HttpStatusCode.NotFound,
            (await buyerClient.PostAsJsonAsync($"/api/orders/{Guid.NewGuid()}/cancel", new { reason = "Missing" })).StatusCode);

        // 4. Shipments queries & error paths (404s, empty status, invalid state transitions, validation error)
        ShipmentResponse[] allShipments = (await warehouseClient.GetFromJsonAsync<ShipmentResponse[]>("/api/shipments"))!;
        ShipmentResponse shipment = Assert.Single(allShipments, s => s.OrderId == placed.OrderId);

        ShipmentResponse[] emptyShipments = (await warehouseClient.GetFromJsonAsync<ShipmentResponse[]>("/api/shipments?status=NoSuchStatus"))!;
        Assert.Empty(emptyShipments);

        Assert.Equal(HttpStatusCode.NotFound, (await warehouseClient.GetAsync($"/api/shipments/{Guid.NewGuid()}")).StatusCode);
        Assert.Equal(HttpStatusCode.NotFound, (await warehouseClient.PostAsync($"/api/shipments/{Guid.NewGuid()}/start-picking", null)).StatusCode);
        Assert.Equal(HttpStatusCode.NotFound, (await warehouseClient.PostAsync($"/api/shipments/{Guid.NewGuid()}/pack", null)).StatusCode);
        Assert.Equal(
            HttpStatusCode.NotFound,
            (await warehouseClient.PostAsJsonAsync($"/api/shipments/{Guid.NewGuid()}/dispatch", new { carrier = "UPS", trackingCode = "T1" })).StatusCode);
        Assert.Equal(HttpStatusCode.NotFound, (await warehouseClient.PostAsync($"/api/shipments/{Guid.NewGuid()}/deliver", null)).StatusCode);

        // Invalid transition: deliver while Pending -> 409 Conflict
        Assert.Equal(HttpStatusCode.Conflict, (await warehouseClient.PostAsync($"/api/shipments/{shipment.Id}/deliver", null)).StatusCode);

        // Validation error: dispatch with empty carrier -> 400
        Assert.Equal(
            HttpStatusCode.BadRequest,
            (await warehouseClient.PostAsJsonAsync($"/api/shipments/{shipment.Id}/dispatch", new { carrier = "", trackingCode = "T1" })).StatusCode);

        // Start picking twice -> second is 409
        Assert.Equal(HttpStatusCode.NoContent, (await warehouseClient.PostAsync($"/api/shipments/{shipment.Id}/start-picking", null)).StatusCode);
        Assert.Equal(HttpStatusCode.Conflict, (await warehouseClient.PostAsync($"/api/shipments/{shipment.Id}/start-picking", null)).StatusCode);

        // Dispatch directly from Picking -> pack after dispatch is 409 -> dispatch again is 409
        Assert.Equal(
            HttpStatusCode.NoContent,
            (await warehouseClient.PostAsJsonAsync($"/api/shipments/{shipment.Id}/dispatch", new { carrier = "UPS", trackingCode = "" })).StatusCode);
        Assert.Equal(HttpStatusCode.Conflict, (await warehouseClient.PostAsync($"/api/shipments/{shipment.Id}/pack", null)).StatusCode);
        Assert.Equal(
            HttpStatusCode.Conflict,
            (await warehouseClient.PostAsJsonAsync($"/api/shipments/{shipment.Id}/dispatch", new { carrier = "UPS", trackingCode = "T2" })).StatusCode);

        await factory.WaitForAsyncProcessingAsync();

        // Cancel order after shipping -> 409 Conflict
        Assert.Equal(
            HttpStatusCode.Conflict,
            (await buyerClient.PostAsJsonAsync($"/api/orders/{placed.OrderId}/cancel", new { reason = "Too late" })).StatusCode);

        // 5. Scoped handler edge cases for Orders & Shipments
        await using AsyncServiceScope scope = factory.Services.CreateAsyncScope();

        ICommandHandler<PlaceOrderCommand, Guid> placeHandler =
            scope.ServiceProvider.GetRequiredService<ICommandHandler<PlaceOrderCommand, Guid>>();

        // Missing customer without FallbackEmail -> CustomerNotFound
        Result<Guid> missingCust = await placeHandler.Handle(new PlaceOrderCommand(
            Guid.NewGuid(),
            FallbackEmail: null,
            FallbackCustomerName: null,
            "1 St",
            "Austin",
            "USA",
            "78701",
            [new PlaceOrderLineRequest(usdProduct.ProductId, 1)]));
        Assert.True(missingCust.IsFailure);
        Assert.Equal("Orders.CustomerNotFound", missingCust.Error.Code);

        // Missing customer WITH FallbackEmail -> auto-creates local Customer projection and places order
        Guid adhocCustomerId = Guid.NewGuid();
        Result<Guid> adhocOrder = await placeHandler.Handle(new PlaceOrderCommand(
            adhocCustomerId,
            FallbackEmail: $"adhoc-{adhocCustomerId:N}@orbit.test",
            FallbackCustomerName: null,
            "1 St",
            "Austin",
            "USA",
            "78701",
            [new PlaceOrderLineRequest(usdProduct.ProductId, 1)]));
        Assert.True(adhocOrder.IsSuccess);

        // UpsertCustomerCommand updates existing customer
        ICommandHandler<UpsertCustomerCommand> upsertCustomer =
            scope.ServiceProvider.GetRequiredService<ICommandHandler<UpsertCustomerCommand>>();
        Assert.True((await upsertCustomer.Handle(new UpsertCustomerCommand(adhocCustomerId, "a@b.io", "Adhoc", "Renamed"))).IsSuccess);

        // Async order state transition handlers on missing orders are idempotent no-ops
        Assert.True((await scope.ServiceProvider.GetRequiredService<ICommandHandler<ConfirmOrderStockCommand>>().Handle(new ConfirmOrderStockCommand(Guid.NewGuid()))).IsSuccess);
        Assert.True((await scope.ServiceProvider.GetRequiredService<ICommandHandler<RejectOrderStockCommand>>().Handle(new RejectOrderStockCommand(Guid.NewGuid(), "none"))).IsSuccess);
        Assert.True((await scope.ServiceProvider.GetRequiredService<ICommandHandler<MarkOrderShippedCommand>>().Handle(new MarkOrderShippedCommand(Guid.NewGuid(), "DHL", "T"))).IsSuccess);
        Assert.True((await scope.ServiceProvider.GetRequiredService<ICommandHandler<MarkOrderDeliveredCommand>>().Handle(new MarkOrderDeliveredCommand(Guid.NewGuid()))).IsSuccess);

        // UserProfileUpdatedIntegrationEventHandler for unknown customer is a clean no-op
        UserProfileUpdatedIntegrationEventHandler profileHandler =
            scope.ServiceProvider.GetRequiredService<UserProfileUpdatedIntegrationEventHandler>();
        await profileHandler.Handle(new Orbit.Modules.Users.IntegrationEvents.UserProfileUpdatedIntegrationEvent(
            Guid.NewGuid(), DateTime.UtcNow, Guid.NewGuid(), "Ghost", "User"));

        // Shipments idempotency: CreateShipmentForOrderCommand on existing order returns same id;
        // CancelShipmentByOrderCommand on missing order & already-dispatched order return Success cleanly
        ICommandHandler<CreateShipmentForOrderCommand, Guid> createShipment =
            scope.ServiceProvider.GetRequiredService<ICommandHandler<CreateShipmentForOrderCommand, Guid>>();
        Result<Guid> existingShipRes = await createShipment.Handle(new CreateShipmentForOrderCommand(
            placed.OrderId, "ORB-X", "R", "S", "C", "CO", "P",
            [new ShipmentItemInput(usdProduct.ProductId, "SKU", "Name", 1)]));
        Assert.True(existingShipRes.IsSuccess);
        Assert.Equal(shipment.Id, existingShipRes.ValueOrThrow);

        ICommandHandler<CancelShipmentByOrderCommand> cancelShipment =
            scope.ServiceProvider.GetRequiredService<ICommandHandler<CancelShipmentByOrderCommand>>();
        Assert.True((await cancelShipment.Handle(new CancelShipmentByOrderCommand(Guid.NewGuid()))).IsSuccess);
        Assert.True((await cancelShipment.Handle(new CancelShipmentByOrderCommand(placed.OrderId))).IsSuccess);

        await factory.WaitForAsyncProcessingAsync();
    }

    [Fact]
    public async Task OidcMode_DisablesLocalPasswordAuth_ReportsOidcArchitecture_AndJitProvisionsClaims()
    {
        await factory.WaitForAsyncProcessingAsync();

        await using WebApplicationFactory<Program> oidcFactory = factory.WithWebHostBuilder(builder =>
        {
            builder.UseSetting("Database:ApplyMigrationsOnStartup", "false");
            builder.UseSetting("Database:SeedDemoData", "false");
            builder.UseSetting("Authentication:Mode", "Oidc");
            builder.UseSetting("Authentication:Oidc:Authority", "https://idp.orbit.test");
            builder.UseSetting("Authentication:Oidc:Audience", "orbit-api");
            builder.UseSetting("Authentication:Oidc:MetadataAddress", "https://idp.orbit.test/.well-known/openid-configuration");
            builder.UseSetting("Authentication:Oidc:ValidIssuers:0", "https://idp.orbit.test");
            builder.UseSetting("Authentication:Oidc:RequireHttpsMetadata", "false");
            builder.UseSetting("Authentication:Oidc:AutoProvisionUsers", "true");
        });

        using HttpClient client = oidcFactory.CreateClient();

        // Architecture endpoint exposes OIDC mode & authority
        HttpResponseMessage archResp = await client.GetAsync("/api/system/architecture");
        Assert.Equal(HttpStatusCode.OK, archResp.StatusCode);
        using JsonDocument doc = JsonDocument.Parse(await archResp.Content.ReadAsStringAsync());
        JsonElement authEl = doc.RootElement.GetProperty("authentication");
        Assert.Equal("Oidc", authEl.GetProperty("mode").GetString());
        Assert.Equal("https://idp.orbit.test", authEl.GetProperty("oidcAuthority").GetString());

        // Local register & login are disabled in OIDC mode
        HttpResponseMessage regDisabled = await client.PostAsJsonAsync("/api/users/register", new
        {
            email = "local@orbit.test",
            password = "Orbit!Password1",
            firstName = "Local",
            lastName = "Blocked"
        });
        Assert.Equal(HttpStatusCode.BadRequest, regDisabled.StatusCode);
        Assert.Contains("Users.LocalAuthDisabled", await regDisabled.Content.ReadAsStringAsync(), StringComparison.Ordinal);

        HttpResponseMessage loginDisabled = await client.PostAsJsonAsync("/api/users/login", new
        {
            email = "admin@orbit.io",
            password = "Orbit!Admin123"
        });
        Assert.Equal(HttpStatusCode.BadRequest, loginDisabled.StatusCode);
        Assert.Contains("Users.LocalAuthDisabled", await loginDisabled.Content.ReadAsStringAsync(), StringComparison.Ordinal);

        // Exercise CustomClaimsTransformation JIT OIDC provisioning & non-Guid sub enrichment
        await using AsyncServiceScope scope = oidcFactory.Services.CreateAsyncScope();
        IClaimsTransformation transformer = scope.ServiceProvider.GetRequiredService<IClaimsTransformation>();

        // Unauthenticated principal is returned untouched
        ClaimsPrincipal unauth = new(new ClaimsIdentity());
        Assert.Same(unauth, await transformer.TransformAsync(unauth));

        // Authenticated external OIDC principal triggers JIT user provisioning and adds orbit_uid, sub(guid), and permissions
        string extSub = $"entra|oid-{Guid.NewGuid():N}";
        ClaimsPrincipal oidcPrincipal = new(new ClaimsIdentity(
        [
            new Claim("sub", extSub),
            new Claim("iss", "https://idp.orbit.test"),
            new Claim("permission", "users:modify"),
            new Claim("orbit_uid", Guid.Empty.ToString()),
            new Claim("email", $"jit-{Guid.NewGuid():N}@acme.io"),
            new Claim("given_name", "Elena"),
            new Claim("family_name", "Oidc")
        ],
        authenticationType: "Bearer"));

        ClaimsPrincipal transformed = await transformer.TransformAsync(oidcPrincipal);
        Assert.True(transformed.HasClaim(c => c.Type == "orbit_uid"));
        Assert.True(transformed.HasClaim(c => c.Type == "permission" && c.Value == "orders:create"));

        Assert.False(transformed.HasClaim("permission", "users:modify"));
        Assert.NotEqual(Guid.Empty.ToString(), transformed.FindFirstValue("orbit_uid"));

        // A second transformation preserves the locally resolved identity.
        ClaimsPrincipal again = await transformer.TransformAsync(transformed);
        Assert.Same(transformed, again);

        ClaimsPrincipal secondIssuer = new(new ClaimsIdentity(
        [
            new Claim("iss", "https://second-idp.orbit.test"),
            new Claim("sub", extSub),
            new Claim("email", $"other-{Guid.NewGuid():N}@acme.io")
        ], "Bearer"));
        ClaimsPrincipal newAccount = await transformer.TransformAsync(secondIssuer);
        Assert.NotNull(newAccount.FindFirstValue("orbit_uid"));
        Assert.NotEqual(transformed.FindFirstValue("orbit_uid"), newAccount.FindFirstValue("orbit_uid"));

        using WebApplicationFactory<Program> missingAudience = factory.WithWebHostBuilder(builder =>
        {
            builder.UseSetting("Authentication:Mode", "Oidc");
            builder.UseSetting("Authentication:Oidc:Authority", "https://idp.orbit.test");
            builder.UseSetting("Authentication:Oidc:Audience", string.Empty);
        });
        Assert.Contains("Audience", Assert.Throws<InvalidOperationException>(() => missingAudience.CreateClient()).Message, StringComparison.Ordinal);
    }

    [Fact]
    public async Task Argon2idPasswordHasher_And_Hs512Jwt_VerifyVectorsRejectMalformedAndUpgradeLegacyHashes()
    {
        await factory.WaitForAsyncProcessingAsync();

        await using AsyncServiceScope scope = factory.Services.CreateAsyncScope();
        Orbit.Modules.Users.Domain.Abstractions.IPasswordHasher hasher =
            scope.ServiceProvider.GetRequiredService<Orbit.Modules.Users.Domain.Abstractions.IPasswordHasher>();

        const string canonicalArgon2idVector =
            "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$ZQGE5cINHkJEr8WLJJ+pZuuJIGyZXKzd6vwppSnqIYE";
        const string legacyPbkdf2Vector =
            "AEE12FFC94473B57590DA31B7A88C652F54DEE2FFD43394DDEEC51F0F9B6C646-000102030405060708090A0B0C0D0E0F";

        Assert.True(hasher.Verify("Orbit!Admin123", canonicalArgon2idVector));
        Assert.False(hasher.Verify("Wrong!Password", canonicalArgon2idVector));
        Assert.True(hasher.Verify("Orbit!Admin123", legacyPbkdf2Vector));
        Assert.False(hasher.Verify("Orbit!Admin123", ""));
        Assert.False(hasher.Verify("Orbit!Admin123", "$argon2id$v=18$m=19456,t=2,p=1$AAEC$AAAA"));
        Assert.False(hasher.Verify("Orbit!Admin123", "$argon2id$v=19$m=bad,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$ZQGE5cINHkJEr8WLJJ+pZuuJIGyZXKzd6vwppSnqIYE"));
        Assert.False(hasher.Verify("Orbit!Admin123", "$argon2id$v=19$x=1$AAECAwQFBgcICQoLDA0ODw$ZQGE5cINHkJEr8WLJJ+pZuuJIGyZXKzd6vwppSnqIYE"));
        Assert.False(hasher.Verify("Orbit!Admin123", "$argon2id$v=19$m=19456,t=2,p=1$A$ZQGE5cINHkJEr8WLJJ+pZuuJIGyZXKzd6vwppSnqIYE"));
        Assert.False(hasher.Verify("Orbit!Admin123", "$argon2id$v=19$m=19456,t=2,p=1$***$***"));
        Assert.False(hasher.Verify("Orbit!Admin123", "not-valid-hex"));
        Assert.False(hasher.Verify("Orbit!Admin123", new string('Z', 64) + "-000102030405060708090A0B0C0D0E0F"));

        string freshHash = hasher.Hash("Orbit!Fresh123");
        Assert.StartsWith("$argon2id$v=19$m=19456,t=2,p=1$", freshHash, StringComparison.Ordinal);
        Assert.True(hasher.Verify("Orbit!Fresh123", freshHash));

        // Login returns an HS512 JWT and transparently upgrades legacy PBKDF2 hashes to Argon2id
        using HttpClient anon = factory.CreateClient();
        string legacyEmail = $"legacy-{Guid.NewGuid():N}@orbit.io";
        HttpResponseMessage regResp = await anon.PostAsJsonAsync("/api/users/register", new
        {
            email = legacyEmail,
            password = "Orbit!Admin123",
            firstName = "Legacy",
            lastName = "Migrator"
        });
        Assert.Equal(HttpStatusCode.Created, regResp.StatusCode);

        // Overwrite DB password_hash with legacy PBKDF2 hash to verify transparent upgrade on login
        Orbit.Common.Application.Data.IDbConnectionFactory dbFactory =
            scope.ServiceProvider.GetRequiredService<Orbit.Common.Application.Data.IDbConnectionFactory>();
        await using System.Data.Common.DbConnection conn = await dbFactory.OpenConnectionAsync();
        await Dapper.SqlMapper.ExecuteAsync(
            conn,
            "UPDATE users.users SET password_hash = @LegacyHash WHERE email = @Email;",
            new { LegacyHash = legacyPbkdf2Vector, Email = legacyEmail });

        HttpResponseMessage loginResp = await anon.PostAsJsonAsync("/api/users/login", new
        {
            email = legacyEmail,
            password = "Orbit!Admin123"
        });
        Assert.Equal(HttpStatusCode.OK, loginResp.StatusCode);
        AuthTokenResponse? auth = await loginResp.Content.ReadFromJsonAsync<AuthTokenResponse>();
        Assert.NotNull(auth);

        // Verify JWT header declares HS512
        string headerB64 = auth.AccessToken.Split('.')[0];
        int rem = headerB64.Length % 4;
        string paddedHeader = headerB64.Replace('-', '+').Replace('_', '/') + (rem == 0 ? "" : new string('=', 4 - rem));
        using JsonDocument jwtHeader = JsonDocument.Parse(Convert.FromBase64String(paddedHeader));
        Assert.Equal("HS512", jwtHeader.RootElement.GetProperty("alg").GetString());

        // Verify password hash in DB was transparently upgraded to Argon2id PHC
        string? upgradedHash = await Dapper.SqlMapper.ExecuteScalarAsync<string>(
            conn,
            "SELECT password_hash FROM users.users WHERE email = @Email;",
            new { Email = legacyEmail });
        Assert.NotNull(upgradedHash);
        Assert.StartsWith("$argon2id$v=19$", upgradedHash, StringComparison.Ordinal);
        Assert.True(hasher.Verify("Orbit!Admin123", upgradedHash));
    }

    private sealed record CreatedUserDto(Guid UserId);

    private sealed record CreatedCategoryDto(Guid CategoryId);

    private sealed record CreatedProductDto(Guid ProductId);

    private sealed record CreatedOrderDto(Guid OrderId);
}
