using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Orbit.Common.Infrastructure;
using Orbit.Common.Infrastructure.Pipeline;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Modules.Catalog.Domain.Abstractions;
using Orbit.Modules.Catalog.Domain.Categories;
using Orbit.Modules.Catalog.Domain.Products;
using Orbit.Modules.Catalog.Infrastructure.Categories;
using Orbit.Modules.Catalog.Infrastructure.Products;
using Orbit.Modules.Catalog.Infrastructure.PublicApi;
using Orbit.Modules.Catalog.PublicApi;

namespace Orbit.Modules.Catalog.Infrastructure;

public static class CatalogModule
{
    public static IServiceCollection AddCatalogModule(
        this IServiceCollection services,
        IConfiguration configuration)
    {
        services.AddModuleApplication(Application.AssemblyReference.Assembly);
        services.AddEndpoints(Presentation.AssemblyReference.Assembly);

        services.AddModuleDatabase<CatalogDbContext>(
            configuration,
            moduleName: "Catalog",
            schemaName: Schemas.Catalog,
            domainAssembly: typeof(Product).Assembly);

        services.AddScoped<ICategoryRepository, CategoryRepository>();
        services.AddScoped<IProductRepository, ProductRepository>();
        services.AddScoped<ICatalogUnitOfWork>(sp => sp.GetRequiredService<CatalogDbContext>());
        services.AddScoped<ICatalogPublicApi, CatalogPublicApi>();

        return services;
    }
}
