package io.orbit.modules.catalog.application;

import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.common.application.PagedList;
import io.orbit.common.domain.Result;
import io.orbit.modules.catalog.application.abstractions.ICatalogReadQueries;
import io.orbit.modules.catalog.application.categories.createcategory.CreateCategoryCommand;
import io.orbit.modules.catalog.application.categories.createcategory.CreateCategoryCommandHandler;
import io.orbit.modules.catalog.application.categories.getcategories.CategoryResponse;
import io.orbit.modules.catalog.application.categories.getcategories.GetCategoriesQuery;
import io.orbit.modules.catalog.application.categories.getcategories.GetCategoriesQueryHandler;
import io.orbit.modules.catalog.application.products.createproduct.CreateProductCommand;
import io.orbit.modules.catalog.application.products.createproduct.CreateProductCommandHandler;
import io.orbit.modules.catalog.application.products.discontinueproduct.DiscontinueProductCommand;
import io.orbit.modules.catalog.application.products.discontinueproduct.DiscontinueProductCommandHandler;
import io.orbit.modules.catalog.application.products.discontinueproduct.ProductDiscontinuedDomainEventHandler;
import io.orbit.modules.catalog.application.products.getproductbyid.GetProductByIdQuery;
import io.orbit.modules.catalog.application.products.getproductbyid.GetProductByIdQueryHandler;
import io.orbit.modules.catalog.application.products.getproductbyid.ProductResponse;
import io.orbit.modules.catalog.application.products.publishproduct.ProductPublishedDomainEventHandler;
import io.orbit.modules.catalog.application.products.publishproduct.PublishProductCommand;
import io.orbit.modules.catalog.application.products.publishproduct.PublishProductCommandHandler;
import io.orbit.modules.catalog.application.products.searchproducts.SearchProductsQuery;
import io.orbit.modules.catalog.application.products.searchproducts.SearchProductsQueryHandler;
import io.orbit.modules.catalog.application.products.updateproductdetails.UpdateProductDetailsCommand;
import io.orbit.modules.catalog.application.products.updateproductdetails.UpdateProductDetailsCommandHandler;
import io.orbit.modules.catalog.application.products.updateproductprice.ProductPriceUpdatedDomainEventHandler;
import io.orbit.modules.catalog.application.products.updateproductprice.UpdateProductPriceCommand;
import io.orbit.modules.catalog.application.products.updateproductprice.UpdateProductPriceCommandHandler;
import io.orbit.modules.catalog.domain.abstractions.ICatalogUnitOfWork;
import io.orbit.modules.catalog.domain.categories.ICategoryRepository;
import io.orbit.modules.catalog.domain.products.IProductRepository;
import java.util.List;
import java.util.UUID;

public final class CatalogApplicationFacade {
    private final CreateCategoryCommandHandler createCategoryHandler;
    private final GetCategoriesQueryHandler getCategoriesHandler;
    private final CreateProductCommandHandler createProductHandler;
    private final PublishProductCommandHandler publishProductHandler;
    private final UpdateProductDetailsCommandHandler updateDetailsHandler;
    private final UpdateProductPriceCommandHandler updatePriceHandler;
    private final DiscontinueProductCommandHandler discontinueProductHandler;
    private final GetProductByIdQueryHandler getProductByIdHandler;
    private final SearchProductsQueryHandler searchProductsHandler;
    private final List<IDomainEventHandler<?>> domainEventHandlers;

    public CatalogApplicationFacade(
            ICategoryRepository categoryRepo,
            IProductRepository productRepo,
            ICatalogReadQueries readQueries,
            IDateTimeProvider clock,
            ICatalogUnitOfWork uow,
            IEventBus eventBus) {
        this.createCategoryHandler = new CreateCategoryCommandHandler(categoryRepo, clock, uow);
        this.getCategoriesHandler = new GetCategoriesQueryHandler(readQueries);
        this.createProductHandler = new CreateProductCommandHandler(categoryRepo, productRepo, clock, uow);
        this.publishProductHandler = new PublishProductCommandHandler(productRepo, clock, uow);
        this.updateDetailsHandler = new UpdateProductDetailsCommandHandler(productRepo, clock, uow);
        this.updatePriceHandler = new UpdateProductPriceCommandHandler(productRepo, clock, uow);
        this.discontinueProductHandler = new DiscontinueProductCommandHandler(productRepo, clock, uow);
        this.getProductByIdHandler = new GetProductByIdQueryHandler(readQueries);
        this.searchProductsHandler = new SearchProductsQueryHandler(readQueries);
        this.domainEventHandlers = List.of(
                new ProductPublishedDomainEventHandler(eventBus),
                new ProductPriceUpdatedDomainEventHandler(eventBus),
                new ProductDiscontinuedDomainEventHandler(eventBus));
    }

    public Result<UUID> createCategory(CreateCategoryCommand cmd) {
        return createCategoryHandler.handle(cmd);
    }

    public Result<List<CategoryResponse>> getCategories() {
        return getCategoriesHandler.handle(new GetCategoriesQuery());
    }

    public Result<UUID> createProduct(CreateProductCommand cmd) {
        return createProductHandler.handle(cmd);
    }

    public Result<Void> publishProduct(PublishProductCommand cmd) {
        return publishProductHandler.handle(cmd);
    }

    public Result<Void> updateDetails(UpdateProductDetailsCommand cmd) {
        return updateDetailsHandler.handle(cmd);
    }

    public Result<Void> updatePrice(UpdateProductPriceCommand cmd) {
        return updatePriceHandler.handle(cmd);
    }

    public Result<Void> discontinueProduct(DiscontinueProductCommand cmd) {
        return discontinueProductHandler.handle(cmd);
    }

    public Result<ProductResponse> getProductById(UUID productId) {
        return getProductByIdHandler.handle(new GetProductByIdQuery(productId));
    }

    public Result<PagedList<ProductResponse>> searchProducts(SearchProductsQuery q) {
        return searchProductsHandler.handle(q);
    }

    public List<IDomainEventHandler<?>> domainEventHandlers() {
        return domainEventHandlers;
    }
}
