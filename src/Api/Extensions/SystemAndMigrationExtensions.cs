using System.Data.Common;
using Dapper;
using Microsoft.AspNetCore.Diagnostics.HealthChecks;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Diagnostics.HealthChecks;
using Npgsql;
using ModularMonolith.Common;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Common.Web;
using ModularMonolith.Modules.Catalog;
using ModularMonolith.Modules.Users;

namespace ModularMonolith.Api.Extensions;

internal static class MigrationAndSeedExtensions
{
    public static async Task ApplyModuleMigrationsAsync(this WebApplication app)
    {
        using IServiceScope scope = app.Services.CreateScope();
        ILogger logger = scope.ServiceProvider.GetRequiredService<ILoggerFactory>().CreateLogger("ModularMonolith.Database");

        // Every module registers its schema and DbContext, so the host never names module internals.
        ModuleSchemaRegistry registry = scope.ServiceProvider.GetRequiredService<ModuleSchemaRegistry>();
        foreach (RegisteredModuleSchema module in registry.Modules)
        {
            DbContext context = (DbContext)scope.ServiceProvider.GetRequiredService(module.DbContextType);
            logger.LogInformation("Applying migrations for {DbContextName}...", module.DbContextType.Name);
            await context.Database.MigrateAsync();
        }

        await VerifyZeroPublicSchemaTablesAsync(scope.ServiceProvider, logger);
    }

    private static async Task VerifyZeroPublicSchemaTablesAsync(
        IServiceProvider serviceProvider,
        ILogger logger)
    {
        NpgsqlDataSource dataSource = serviceProvider.GetRequiredService<NpgsqlDataSource>();
        await using DbConnection connection = await dataSource.OpenConnectionAsync();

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
        ILogger logger = services.GetRequiredService<ILoggerFactory>().CreateLogger("ModularMonolith.DemoSeed");

        if (seedPasswordPersonas)
        {
            await services.SeedDemoUsersAsync(SystemEndpoints.DemoPersonas
                .Select(p => new DemoUser(p.Email, p.Password, p.FirstName, p.LastName, p.Role)));
        }

        await services.SeedDemoCatalogAsync(logger);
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
            "admin@example.com",
            "Demo!Admin123",
            "Elena",
            "Vance",
            "Full access across Users, Catalog, Inventory, Orders, Shipments, and System telemetry."),
        new(
            "Catalog Manager",
            "CatalogManager",
            "catalog@example.com",
            "Demo!Catalog123",
            "Marcus",
            "Chen",
            "Manages categories, SKUs, pricing, and product lifecycle transitions."),
        new(
            "Warehouse Operator",
            "WarehouseOperator",
            "warehouse@example.com",
            "Demo!Warehouse123",
            "Sora",
            "Takahashi",
            "Manages warehouse stock, restocks, picking, packing, carrier dispatch, and delivery."),
        new(
            "B2B Buyer",
            "Customer",
            "buyer@example.com",
            "Demo!Buyer123",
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
                Service = "Modular Monolith",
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
