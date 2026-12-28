using Microsoft.Extensions.Options;
using Microsoft.OpenApi;
using ModularMonolith.Api.Extensions;
using ModularMonolith.Common;
using ModularMonolith.Common.Auth;
using ModularMonolith.Common.Web;
using ModularMonolith.Modules.Catalog;
using ModularMonolith.Modules.Inventory;
using ModularMonolith.Modules.Orders;
using ModularMonolith.Modules.Shipments;
using ModularMonolith.Modules.Users;
using Scalar.AspNetCore;

WebApplicationBuilder builder = WebApplication.CreateBuilder(args);

builder.Logging.AddAppOpenTelemetryLogging(builder.Configuration, "ModularMonolith.Api");

builder.Services.AddExceptionHandler<GlobalExceptionHandler>();
builder.Services.AddProblemDetails();

// The schema generator cannot see through the converter that reads request text, so it leaves strings untyped.
builder.Services.AddOpenApi(options =>
{
    options.OpenApiVersion = OpenApiSpecVersion.OpenApi3_1;
    options.AddSchemaTransformer((schema, context, _) =>
    {
        if (context.JsonTypeInfo.Type == typeof(string))
        {
            schema.Type = context.JsonPropertyInfo is { IsSetNullable: true } or { IsGetNullable: true }
                ? JsonSchemaType.String | JsonSchemaType.Null
                : JsonSchemaType.String;
        }

        return Task.CompletedTask;
    });
});

string[] allowedOrigins = builder.Configuration
    .GetSection("Cors:AllowedOrigins")
    .Get<string[]>() ??
    [
        "http://localhost:3000",
        "http://127.0.0.1:3000",
        "http://localhost:5173",
        "http://127.0.0.1:5173"
    ];

builder.Services.AddCors(options =>
{
    options.AddPolicy("Web", policy =>
        policy.WithOrigins(allowedOrigins)
            .AllowAnyHeader()
            .AllowAnyMethod());
});

builder.Services.AddCommonInfrastructure(builder.Configuration, "ModularMonolith.Api", builder.Environment.IsDevelopment());

builder.Services.AddUsersModule(builder.Configuration);
builder.Services.AddCatalogModule(builder.Configuration);
builder.Services.AddInventoryModule(builder.Configuration);
builder.Services.AddOrdersModule(builder.Configuration);
builder.Services.AddShipmentsModule(builder.Configuration);

WebApplication app = builder.Build();

bool applyMigrations = app.Configuration.GetValue("Database:ApplyMigrationsOnStartup", app.Environment.IsDevelopment());
bool seedDemoData = app.Environment.IsDevelopment() && app.Configuration.GetValue("Database:SeedDemoData", true);

bool seedPasswordPersonas = seedDemoData &&
    !app.Services.GetRequiredService<IOptions<AuthenticationSettings>>().Value.IsOidcMode;

if (applyMigrations)
{
    await app.ApplyModuleMigrationsAsync();
}

if (seedDemoData)
{
    await app.SeedDemoWorkspaceAsync(seedPasswordPersonas);
}

await app.EnsureFirstAdminAsync();

app.MapOpenApi();
app.MapScalarApiReference();

app.UseTrustedProxyForwarding();
app.UseExceptionHandler();
app.UseRoutingProblemDetails();
app.UseCors("Web");

app.UseAuthentication();
app.UseAuthorization();
app.UseRateLimiter();
app.UseReadableQueryStrings();

app.MapSystemEndpoints(exposeDemoPersonas: seedPasswordPersonas);
app.MapUsersEndpoints();
app.MapCatalogEndpoints();
app.MapInventoryEndpoints();
app.MapOrdersEndpoints();
app.MapShipmentsEndpoints();

await app.RunAsync();
