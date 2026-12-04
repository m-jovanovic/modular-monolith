using System.Data.Common;
using Dapper;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Diagnostics.HealthChecks;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Diagnostics.HealthChecks;
using Microsoft.Extensions.Logging;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Infrastructure.Data;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Modules.Catalog.Application.Categories.CreateCategory;
using Orbit.Modules.Catalog.Application.Categories.GetCategories;
using Orbit.Modules.Catalog.Application.Products.CreateProduct;
using Orbit.Modules.Catalog.Infrastructure;
using Orbit.Modules.Inventory.Infrastructure;
using Orbit.Modules.Orders.Infrastructure;
using Orbit.Modules.Shipments.Infrastructure;
using Orbit.Modules.Users.Application.Authentication.RegisterUser;
using Orbit.Modules.Users.Infrastructure;

namespace Orbit.Api.Extensions;

internal static class MigrationAndSeedExtensions
{
    public static async Task ApplyModuleMigrationsAsync(this WebApplication app)
    {
        using IServiceScope scope = app.Services.CreateScope();
        ILogger logger = scope.ServiceProvider.GetRequiredService<ILoggerFactory>().CreateLogger("Orbit.Database");

        await MigrateContextAsync<UsersDbContext>(scope.ServiceProvider, logger);
        await MigrateContextAsync<CatalogDbContext>(scope.ServiceProvider, logger);
        await MigrateContextAsync<InventoryDbContext>(scope.ServiceProvider, logger);
        await MigrateContextAsync<OrdersDbContext>(scope.ServiceProvider, logger);
        await MigrateContextAsync<ShipmentsDbContext>(scope.ServiceProvider, logger);

        await VerifyZeroPublicSchemaTablesAsync(scope.ServiceProvider, logger);
    }

    private static async Task MigrateContextAsync<TDbContext>(
        IServiceProvider serviceProvider,
        ILogger logger)
        where TDbContext : DbContext
    {
        TDbContext context = serviceProvider.GetRequiredService<TDbContext>();
        logger.LogInformation("Applying migrations for {DbContextName}...", typeof(TDbContext).Name);
        await context.Database.MigrateAsync();
    }

    private static async Task VerifyZeroPublicSchemaTablesAsync(
        IServiceProvider serviceProvider,
        ILogger logger)
    {
        IDbConnectionFactory connectionFactory = serviceProvider.GetRequiredService<IDbConnectionFactory>();
        await using DbConnection connection = await connectionFactory.OpenConnectionAsync();

        const string sql =
            """
            SELECT table_name
            FROM information_schema.tables
            WHERE table_schema = 'public'
              AND table_type = 'BASE TABLE'
            ORDER BY table_name;
            """;

        string[] leakedTables = (await connection.QueryAsync<string>(sql)).ToArray();
        if (leakedTables.Length > 0)
        {
            throw new InvalidOperationException(
                $"Schema isolation violation: tables found in 'public' schema: {string.Join(", ", leakedTables)}");
        }

        logger.LogInformation("Verified strict schema-per-module isolation: 0 tables in 'public' schema.");
    }

    public static async Task SeedDemoWorkspaceAsync(this WebApplication app, bool seedPasswordPersonas)
    {
        using IServiceScope scope = app.Services.CreateScope();
        IServiceProvider services = scope.ServiceProvider;
        ILogger logger = services.GetRequiredService<ILoggerFactory>().CreateLogger("Orbit.DemoSeed");

        if (seedPasswordPersonas)
        {
            ICommandHandler<RegisterUserCommand, Guid> registerUser =
                services.GetRequiredService<ICommandHandler<RegisterUserCommand, Guid>>();

            foreach (DemoPersonaDescriptor persona in SystemEndpoints.DemoPersonas)
            {
                await registerUser.Handle(new RegisterUserCommand(
                    persona.Email,
                    persona.Password,
                    persona.FirstName,
                    persona.LastName,
                    persona.Role));
            }
        }

        IQueryHandler<GetCategoriesQuery, IReadOnlyCollection<CategoryResponse>> getCategories =
            services.GetRequiredService<IQueryHandler<GetCategoriesQuery, IReadOnlyCollection<CategoryResponse>>>();

        Result<IReadOnlyCollection<CategoryResponse>> existingCategories = await getCategories.Handle(new GetCategoriesQuery());
        if (existingCategories is IReadOnlyCollection<CategoryResponse> cats && cats.Count > 0)
        {
            return;
        }

        logger.LogInformation("Seeding initial Orbit B2B catalog and warehouse stock...");

        ICommandHandler<CreateCategoryCommand, Guid> createCategory =
            services.GetRequiredService<ICommandHandler<CreateCategoryCommand, Guid>>();
        ICommandHandler<CreateProductCommand, Guid> createProduct =
            services.GetRequiredService<ICommandHandler<CreateProductCommand, Guid>>();

        Result<Guid> computeCat = await createCategory.Handle(new CreateCategoryCommand(
            "compute-nodes",
            "Compute & Rack Nodes",
            "High-density rack servers and AI inference blade units."));

        Result<Guid> networkCat = await createCategory.Handle(new CreateCategoryCommand(
            "optical-networking",
            "Optical Networking",
            "Top-of-rack switches, transceivers, and low-latency interconnects."));

        Result<Guid> edgeCat = await createCategory.Handle(new CreateCategoryCommand(
            "industrial-edge",
            "Industrial Edge Gateways",
            "Ruggedized telemetry gateways and DIN-rail sensor controllers."));

        if (computeCat is Guid computeCategoryId)
        {
            await createProduct.Handle(new CreateProductCommand(
                computeCategoryId,
                "SRV-BLADE-X2",
                "Orbit Blade Server X2 (64-Core)",
                "Dual-socket 2U rackmount compute node with redundant NVMe bays.",
                4250.00m,
                "USD",
                14800,
                InitialStockQuantity: 18,
                ReorderThreshold: 5,
                PublishImmediately: true));

            await createProduct.Handle(new CreateProductCommand(
                computeCategoryId,
                "GPU-MOD-H200",
                "Tensor Accelerator Module 141GB",
                "High-bandwidth PCIe Gen5 inference accelerator card â€” scarce allocation.",
                8900.00m,
                "USD",
                3200,
                InitialStockQuantity: 2,
                ReorderThreshold: 3,
                PublishImmediately: true));
        }

        if (networkCat is Guid networkCategoryId)
        {
            await createProduct.Handle(new CreateProductCommand(
                networkCategoryId,
                "SW-TOR-400G",
                "32-Port 400GbE Top-of-Rack Switch",
                "Non-blocking L2/L3 spine-leaf optical switch with redundant PSUs.",
                6100.00m,
                "USD",
                9400,
                InitialStockQuantity: 12,
                ReorderThreshold: 4,
                PublishImmediately: true));

            await createProduct.Handle(new CreateProductCommand(
                networkCategoryId,
                "OPT-QSFP-DD",
                "400G QSFP-DD Optical Transceiver",
                "Single-mode 2km optical transceiver module for data center fabrics.",
                390.00m,
                "USD",
                180,
                InitialStockQuantity: 60,
                ReorderThreshold: 15,
                PublishImmediately: true));
        }

        if (edgeCat is Guid edgeCategoryId)
        {
            await createProduct.Handle(new CreateProductCommand(
                edgeCategoryId,
                "EDG-GW-PRO",
                "Rugged Industrial Telemetry Gateway",
                "IP67 fanless edge controller with dual LTE/5G uplink and Modbus/OPC-UA.",
                1150.00m,
                "USD",
                2100,
                InitialStockQuantity: 24,
                ReorderThreshold: 6,
                PublishImmediately: true));

            await createProduct.Handle(new CreateProductCommand(
                edgeCategoryId,
                "EDG-NPU-MINI",
                "Compact Vision Edge Unit (Draft)",
                "Next-generation DIN-rail optical inspection unit awaiting final QA sign-off.",
                780.00m,
                "USD",
                950,
                InitialStockQuantity: 15,
                ReorderThreshold: 5,
                PublishImmediately: false));
        }
    }
}

internal sealed record DemoPersonaDescriptor(
    string Label,
    string Role,
    string Email,
    string Password,
    string FirstName,
    string LastName,
    string Summary);

internal static class SystemEndpoints
{
    private static readonly string[] OtelSignals = ["Traces", "Metrics", "Logs"];
    internal static readonly IReadOnlyList<DemoPersonaDescriptor> DemoPersonas =
    [
        new(
            "Platform Admin",
            "Admin",
            "admin@orbit.io",
            "Orbit!Admin123",
            "Elena",
            "Vance",
            "Full access across Users, Catalog, Inventory, Orders, Shipments, and System telemetry."),
        new(
            "Catalog Manager",
            "CatalogManager",
            "catalog@orbit.io",
            "Orbit!Catalog123",
            "Marcus",
            "Chen",
            "Manages categories, SKUs, pricing, and product lifecycle transitions."),
        new(
            "Warehouse Operator",
            "WarehouseOperator",
            "warehouse@orbit.io",
            "Orbit!Warehouse123",
            "Sora",
            "Takahashi",
            "Manages warehouse stock, restocks, picking, packing, carrier dispatch, and delivery."),
        new(
            "B2B Buyer",
            "Customer",
            "buyer@orbit.io",
            "Orbit!Buyer123",
            "Liam",
            "O'Connor",
            "Browses active SKUs, submits purchase orders, and tracks or cancels orders.")
    ];

    public static void MapSystemEndpoints(this IEndpointRouteBuilder app, bool exposeDemoPersonas)
    {
        app.MapHealthChecks("/health", new HealthCheckOptions
        {
            Predicate = _ => false,
            ResponseWriter = WriteHealthResponseAsync
        });

        app.MapHealthChecks("/ready", new HealthCheckOptions
        {
            Predicate = check => check.Tags.Contains("ready"),
            ResponseWriter = WriteHealthResponseAsync
        });

        app.MapGet("api/system/architecture", (
            Microsoft.Extensions.Configuration.IConfiguration configuration,
            ModuleSchemaRegistry schemaRegistry,
            IEventBusDiagnostics eventBusDiagnostics) =>
        {
            var modules = schemaRegistry.Modules
                .OrderBy(m => m.ModuleName, StringComparer.Ordinal)
                .Select(m => new
                {
                    m.ModuleName,
                    m.SchemaName,
                    DbContext = m.DbContextType.Name
                })
                .ToArray();

            string authMode = configuration["Authentication:Mode"] ?? "LocalJwt";
            string? otlpEndpoint = configuration["OTEL_EXPORTER_OTLP_ENDPOINT"];

            return Results.Ok(new
            {
                Service = "Orbit Modular Monolith",
                Runtime = ".NET 11 (ASP.NET Core + EF Core / Dapper)",
                DatabaseEngine = "PostgreSQL 18 (Schema-per-Module)",
                MessagingTransport = eventBusDiagnostics.TransportDisplayDescription,
                Authentication = new
                {
                    Mode = authMode,
                    AuthorizationModel = "In-App RBAC (IPermissionService + ClaimsTransformation)",
                    OidcAuthority = string.Equals(authMode, "Oidc", StringComparison.OrdinalIgnoreCase)
                        ? configuration["Authentication:Oidc:Authority"]
                        : null
                },
                OpenTelemetry = new
                {
                    OtlpExporterEnabled = !string.IsNullOrWhiteSpace(otlpEndpoint),
                    OtlpEndpoint = otlpEndpoint,
                    Signals = OtelSignals
                },
                Modules = modules,
                EventBus = eventBusDiagnostics.GetSnapshot()
            });
        })
        .AllowAnonymous()
        .WithTags("System");

        app.MapPost("api/system/event-bus/dead-letters/{id:guid}/replay", async (
            Guid id,
            IEventBusDiagnostics diagnostics,
            CancellationToken cancellationToken) =>
        {
            bool replayed = await diagnostics.ReplayDeadLetterAsync(id, cancellationToken);
            return replayed ? Results.NoContent() : Results.NotFound();
        })
        .RequirePermission("system:read")
        .WithTags("System");

        if (exposeDemoPersonas)
        {
            app.MapGet("api/system/demo-personas", () => Results.Ok(DemoPersonas))
                .AllowAnonymous()
                .WithTags("System");
        }
    }

    private static Task WriteHealthResponseAsync(HttpContext context, HealthReport report)
    {
        context.Response.ContentType = "application/json; charset=utf-8";

        var payload = new
        {
            status = report.Status.ToString(),
            totalDurationMs = Math.Round(report.TotalDuration.TotalMilliseconds, 2),
            checks = report.Entries.Select(e => new
            {
                name = e.Key,
                status = e.Value.Status.ToString(),
                durationMs = Math.Round(e.Value.Duration.TotalMilliseconds, 2),
                error = e.Value.Exception?.Message
            })
        };

        return context.Response.WriteAsJsonAsync(payload, context.RequestAborted);
    }
}
