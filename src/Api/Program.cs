using Orbit.Api.Extensions;
using Orbit.Common;
using Orbit.Common.Web;
using Orbit.Modules.Catalog;
using Orbit.Modules.Catalog.Database;
using Orbit.Modules.Inventory;
using Orbit.Modules.Inventory.Database;
using Orbit.Modules.Orders;
using Orbit.Modules.Orders.Database;
using Orbit.Modules.Shipments;
using Orbit.Modules.Shipments.Database;
using Orbit.Modules.Users;
using Orbit.Modules.Users.Database;
using Scalar.AspNetCore;

WebApplicationBuilder builder = WebApplication.CreateBuilder(args);

builder.Logging.AddOrbitOpenTelemetryLogging(builder.Configuration, "Orbit.Api");

builder.Services.AddExceptionHandler<GlobalExceptionHandler>();
builder.Services.AddProblemDetails();

builder.Services.AddOpenApi();

string[] allowedOrigins = builder.Configuration
    .GetSection("Cors:AllowedOrigins")
    .Get<string[]>() ?? ["http://localhost:3000", "http://localhost:5173"];

builder.Services.AddCors(options =>
{
    options.AddPolicy("OrbitWeb", policy =>
        policy.WithOrigins(allowedOrigins)
            .AllowAnyHeader()
            .AllowAnyMethod());
});

builder.Services.AddCommonInfrastructure(builder.Configuration, "Orbit.Api");

builder.Services.AddUsersModule(builder.Configuration);
builder.Services.AddCatalogModule(builder.Configuration);
builder.Services.AddInventoryModule(builder.Configuration);
builder.Services.AddOrdersModule(builder.Configuration);
builder.Services.AddShipmentsModule(builder.Configuration);

WebApplication app = builder.Build();

bool applyMigrations = app.Configuration.GetValue("Database:ApplyMigrationsOnStartup", app.Environment.IsDevelopment());
bool seedDemoData = app.Environment.IsDevelopment() && app.Configuration.GetValue("Database:SeedDemoData", true);

bool seedPasswordPersonas = seedDemoData &&
    !string.Equals(app.Configuration["Authentication:Mode"], "Oidc", StringComparison.OrdinalIgnoreCase);

if (applyMigrations)
{
    await app.ApplyModuleMigrationsAsync();
}

if (seedDemoData)
{
    await app.SeedDemoWorkspaceAsync(seedPasswordPersonas);
}

app.MapOpenApi();
app.MapScalarApiReference();

app.UseExceptionHandler();
app.UseCors("OrbitWeb");

app.UseAuthentication();
app.UseAuthorization();

app.MapSystemEndpoints(exposeDemoPersonas: seedPasswordPersonas);
app.MapUsersEndpoints();
app.MapCatalogEndpoints();
app.MapInventoryEndpoints();
app.MapOrdersEndpoints();
app.MapShipmentsEndpoints();

await app.RunAsync();

public partial class Program
{
    protected Program()
    {
    }
}
