using FluentValidation;
using Microsoft.AspNetCore.Routing;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Outbox;
using ModularMonolith.Modules.Catalog.Contracts;
using ModularMonolith.Modules.Catalog.Database;
using ModularMonolith.Modules.Catalog.Domain.Products;
using ModularMonolith.Modules.Catalog.Features.Categories;
using ModularMonolith.Modules.Catalog.Features.Products;

namespace ModularMonolith.Modules.Catalog;

public static class CatalogModule
{
    public static IServiceCollection AddCatalogModule(
        this IServiceCollection services,
        IConfiguration configuration)
    {
        services.AddScoped<CreateCategoryCommandHandler>();
        services.AddScoped<CreateProductCommandHandler>();
        services.AddScoped<DiscontinueProductCommandHandler>();
        services.AddScoped<GetCategoriesQueryHandler>();
        services.AddScoped<GetProductByIdQueryHandler>();
        services.AddScoped<PublishProductCommandHandler>();
        services.AddScoped<SearchProductsQueryHandler>();
        services.AddScoped<UpdateProductDetailsCommandHandler>();
        services.AddScoped<UpdateProductPriceCommandHandler>();

        services.AddSingleton<IValidator<CreateCategoryCommand>, CreateCategoryCommandValidator>();
        services.AddSingleton<IValidator<CreateProductCommand>, CreateProductCommandValidator>();
        services.AddSingleton<IValidator<DiscontinueProductCommand>, DiscontinueProductCommandValidator>();
        services.AddSingleton<IValidator<PublishProductCommand>, PublishProductCommandValidator>();
        services.AddSingleton<IValidator<UpdateProductDetailsCommand>, UpdateProductDetailsCommandValidator>();
        services.AddSingleton<IValidator<UpdateProductPriceCommand>, UpdateProductPriceCommandValidator>();

        services.AddScoped<IDomainEventHandler<ProductDiscontinuedDomainEvent>, ProductDiscontinuedDomainEventHandler>();
        services.AddScoped<IDomainEventHandler<ProductPriceUpdatedDomainEvent>, ProductPriceUpdatedDomainEventHandler>();
        services.AddScoped<IDomainEventHandler<ProductPublishedDomainEvent>, ProductPublishedDomainEventHandler>();

        services.AddModuleDatabase<CatalogDbContext>(
            configuration,
            moduleName: "Catalog",
            schemaName: Schemas.Catalog,
            domainAssembly: typeof(Product).Assembly);

        services.AddScoped<ICatalogPublicApi, CatalogPublicApi>();

        return services;
    }

    public static IEndpointRouteBuilder MapCatalogEndpoints(this IEndpointRouteBuilder app)
    {
        CreateCategoryEndpoint.MapEndpoint(app);
        GetCategoriesEndpoint.MapEndpoint(app);
        CreateProductEndpoint.MapEndpoint(app);
        DiscontinueProductEndpoint.MapEndpoint(app);
        GetProductByIdEndpoint.MapEndpoint(app);
        PublishProductEndpoint.MapEndpoint(app);
        SearchProductsEndpoint.MapEndpoint(app);
        UpdateProductDetailsEndpoint.MapEndpoint(app);
        UpdateProductPriceEndpoint.MapEndpoint(app);

        return app;
    }

    public static async Task SeedDemoCatalogAsync(this IServiceProvider services, ILogger logger)
    {
        GetCategoriesQueryHandler getCategories =
            services.GetRequiredService<GetCategoriesQueryHandler>();

        Result<IReadOnlyCollection<CategoryResponse>> existingCategories = await getCategories.Handle(new GetCategoriesQuery());
        if (existingCategories is IReadOnlyCollection<CategoryResponse> cats && cats.Count > 0)
        {
            return;
        }

        logger.LogInformation("Seeding initial B2B catalog and warehouse stock...");

        CreateCategoryCommandHandler createCategory =
            services.GetRequiredService<CreateCategoryCommandHandler>();
        CreateProductCommandHandler createProduct =
            services.GetRequiredService<CreateProductCommandHandler>();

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
                "Rackmount Blade Server X2 (64-Core)",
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
