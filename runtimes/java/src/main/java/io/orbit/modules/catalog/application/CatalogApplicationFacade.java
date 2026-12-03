package io.orbit.modules.catalog.application;

import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.common.application.PagedList;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.modules.catalog.application.CatalogContracts.CategoryResponse;
import io.orbit.modules.catalog.application.CatalogContracts.CreateCategoryCommand;
import io.orbit.modules.catalog.application.CatalogContracts.CreateProductCommand;
import io.orbit.modules.catalog.application.CatalogContracts.DiscontinueProductCommand;
import io.orbit.modules.catalog.application.CatalogContracts.ICatalogReadQueries;
import io.orbit.modules.catalog.application.CatalogContracts.ProductResponse;
import io.orbit.modules.catalog.application.CatalogContracts.PublishProductCommand;
import io.orbit.modules.catalog.application.CatalogContracts.SearchProductsQuery;
import io.orbit.modules.catalog.application.CatalogContracts.UpdateProductDetailsCommand;
import io.orbit.modules.catalog.application.CatalogContracts.UpdateProductPriceCommand;
import io.orbit.modules.catalog.domain.CatalogDomainTypes.CatalogErrors;
import io.orbit.modules.catalog.domain.CatalogDomainTypes.ICatalogUnitOfWork;
import io.orbit.modules.catalog.domain.CatalogDomainTypes.ICategoryRepository;
import io.orbit.modules.catalog.domain.CatalogDomainTypes.IProductRepository;
import io.orbit.modules.catalog.domain.CatalogDomainTypes.ProductDiscontinuedDomainEvent;
import io.orbit.modules.catalog.domain.CatalogDomainTypes.ProductPriceUpdatedDomainEvent;
import io.orbit.modules.catalog.domain.CatalogDomainTypes.ProductPublishedDomainEvent;
import io.orbit.modules.catalog.domain.Category;
import io.orbit.modules.catalog.domain.Product;
import io.orbit.modules.catalog.integrationevents.ProductDiscontinuedIntegrationEvent;
import io.orbit.modules.catalog.integrationevents.ProductPriceUpdatedIntegrationEvent;
import io.orbit.modules.catalog.integrationevents.ProductPublishedIntegrationEvent;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

public final class CatalogApplicationFacade {
    private static final Pattern CODE_PATTERN = Pattern.compile("^[a-zA-Z0-9-]+$");

    private final ICategoryRepository categoryRepo;
    private final IProductRepository productRepo;
    private final ICatalogReadQueries readQueries;
    private final IDateTimeProvider clock;
    private final ICatalogUnitOfWork uow;
    private final IEventBus eventBus;

    public CatalogApplicationFacade(
            ICategoryRepository categoryRepo,
            IProductRepository productRepo,
            ICatalogReadQueries readQueries,
            IDateTimeProvider clock,
            ICatalogUnitOfWork uow,
            IEventBus eventBus) {
        this.categoryRepo = categoryRepo;
        this.productRepo = productRepo;
        this.readQueries = readQueries;
        this.clock = clock;
        this.uow = uow;
        this.eventBus = eventBus;
    }

    public Result<UUID> createCategory(CreateCategoryCommand cmd) {
        String desc = cmd.description() != null ? cmd.description() : "";
        Optional<ValidationDomainError> err = ValidationSupport.create()
                .notBlank("Slug", cmd.slug()).maxLength("Slug", cmd.slug(), 80)
                .matches("Slug", cmd.slug(), CODE_PATTERN, "'Slug' must contain only letters, digits, or hyphens.")
                .notBlank("Name", cmd.name()).maxLength("Name", cmd.name(), 120)
                .maxLength("Description", desc, 500)
                .build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }

        String normalizedSlug = cmd.slug().trim().toLowerCase(Locale.ROOT);
        return uow.inTransaction(() -> {
            if (categoryRepo.existsBySlug(normalizedSlug)) {
                return Result.failure(CatalogErrors.CATEGORY_SLUG_EXISTS);
            }
            Result<Category> created = Category.create(normalizedSlug, cmd.name(), desc, clock.utcNow());
            if (created.isFailure()) {
                return Result.failure(created.error());
            }
            categoryRepo.insert(created.value());
            return Result.success(created.value().id());
        });
    }

    public Result<List<CategoryResponse>> getCategories() {
        return Result.success(readQueries.findAllCategories());
    }

    public Result<UUID> createProduct(CreateProductCommand cmd) {
        String desc = cmd.description() != null ? cmd.description() : "";
        String curr = cmd.currency() != null ? cmd.currency() : "USD";
        Optional<ValidationDomainError> err = ValidationSupport.create()
                .notEmptyUuid("CategoryId", cmd.categoryId())
                .notBlank("Sku", cmd.sku()).maxLength("Sku", cmd.sku(), 40)
                .matches("Sku", cmd.sku(), CODE_PATTERN, "'Sku' must contain only letters, digits, or hyphens.")
                .notBlank("Name", cmd.name()).maxLength("Name", cmd.name(), 200)
                .maxLength("Description", desc, 2000)
                .greaterThanZero("UnitPrice", cmd.unitPrice())
                .notBlank("Currency", curr).exactLength("Currency", curr, 3)
                .greaterThanZero("WeightGrams", cmd.weightGrams())
                .nonNegative("InitialStockQuantity", cmd.initialStockQuantity())
                .nonNegative("ReorderThreshold", cmd.reorderThreshold())
                .build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }

        String normalizedSku = cmd.sku().trim().toUpperCase(Locale.ROOT);
        return uow.inTransaction(() -> {
            if (categoryRepo.getCategoryById(cmd.categoryId()).isEmpty()) {
                return Result.failure(CatalogErrors.categoryNotFound(cmd.categoryId()));
            }
            if (productRepo.existsBySku(normalizedSku)) {
                return Result.failure(CatalogErrors.duplicateSku(normalizedSku));
            }

            Instant now = clock.utcNow();
            Result<Product> draft = Product.createDraft(
                    cmd.categoryId(),
                    normalizedSku,
                    cmd.name(),
                    desc,
                    cmd.unitPrice(),
                    curr,
                    cmd.weightGrams(),
                    cmd.initialStockQuantity(),
                    cmd.reorderThreshold(),
                    now);
            if (draft.isFailure()) {
                return Result.failure(draft.error());
            }

            Product product = draft.value();
            if (cmd.publishImmediately()) {
                Result<Void> pub = product.publish(now);
                if (pub.isFailure()) {
                    return Result.failure(pub.error());
                }
            }

            productRepo.insert(product);
            return Result.success(product.id());
        });
    }

    public Result<Void> publishProduct(PublishProductCommand cmd) {
        Optional<ValidationDomainError> err = ValidationSupport.create()
                .notEmptyUuid("ProductId", cmd.productId())
                .build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }

        return uow.inTransaction(() -> {
            Optional<Product> opt = productRepo.getProductById(cmd.productId());
            if (opt.isEmpty()) {
                return Result.failure(CatalogErrors.productNotFound(cmd.productId()));
            }
            Product p = opt.get();
            Result<Void> res = p.publish(clock.utcNow());
            if (res.isFailure()) {
                return res;
            }
            productRepo.update(p);
            return Result.success();
        });
    }

    public Result<Void> updateDetails(UpdateProductDetailsCommand cmd) {
        String desc = cmd.description() != null ? cmd.description() : "";
        Optional<ValidationDomainError> err = ValidationSupport.create()
                .notEmptyUuid("ProductId", cmd.productId())
                .notBlank("Name", cmd.name()).maxLength("Name", cmd.name(), 200)
                .maxLength("Description", desc, 2000)
                .greaterThanZero("WeightGrams", cmd.weightGrams())
                .build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }

        return uow.inTransaction(() -> {
            Optional<Product> opt = productRepo.getProductById(cmd.productId());
            if (opt.isEmpty()) {
                return Result.failure(CatalogErrors.productNotFound(cmd.productId()));
            }
            Product p = opt.get();
            Result<Void> res = p.updateDetails(cmd.name(), desc, cmd.weightGrams(), clock.utcNow());
            if (res.isFailure()) {
                return res;
            }
            productRepo.update(p);
            return Result.success();
        });
    }

    public Result<Void> updatePrice(UpdateProductPriceCommand cmd) {
        Optional<ValidationDomainError> err = ValidationSupport.create()
                .notEmptyUuid("ProductId", cmd.productId())
                .greaterThanZero("UnitPrice", cmd.unitPrice())
                .build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }

        return uow.inTransaction(() -> {
            Optional<Product> opt = productRepo.getProductById(cmd.productId());
            if (opt.isEmpty()) {
                return Result.failure(CatalogErrors.productNotFound(cmd.productId()));
            }
            Product p = opt.get();
            Result<Void> res = p.updatePrice(cmd.unitPrice(), clock.utcNow());
            if (res.isFailure()) {
                return res;
            }
            productRepo.update(p);
            return Result.success();
        });
    }

    public Result<Void> discontinueProduct(DiscontinueProductCommand cmd) {
        Optional<ValidationDomainError> err = ValidationSupport.create()
                .notEmptyUuid("ProductId", cmd.productId())
                .build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }

        return uow.inTransaction(() -> {
            Optional<Product> opt = productRepo.getProductById(cmd.productId());
            if (opt.isEmpty()) {
                return Result.failure(CatalogErrors.productNotFound(cmd.productId()));
            }
            Product p = opt.get();
            Result<Void> res = p.discontinue(clock.utcNow());
            if (res.isFailure()) {
                return res;
            }
            productRepo.update(p);
            return Result.success();
        });
    }

    public Result<ProductResponse> getProductById(UUID productId) {
        return readQueries.findProductById(productId)
                .map(Result::success)
                .orElseGet(() -> Result.failure(CatalogErrors.productNotFound(productId)));
    }

    public Result<PagedList<ProductResponse>> searchProducts(SearchProductsQuery q) {
        int page = Math.max(1, q.page());
        int pageSize = Math.clamp(q.pageSize(), 1, 100);
        String pattern = (q.searchTerm() == null || q.searchTerm().isBlank())
                ? null
                : "%" + q.searchTerm().trim() + "%";
        String status = (q.status() == null || q.status().isBlank()) ? null : q.status().trim();
        return Result.success(readQueries.searchProducts(pattern, q.categoryId(), status, page, pageSize));
    }

    public List<IDomainEventHandler<?>> domainEventHandlers() {
        IDomainEventHandler<ProductPublishedDomainEvent> onPublished = new IDomainEventHandler<>() {
            @Override
            public Class<ProductPublishedDomainEvent> eventType() {
                return ProductPublishedDomainEvent.class;
            }

            @Override
            public void handle(ProductPublishedDomainEvent ev) {
                eventBus.publish(new ProductPublishedIntegrationEvent(
                        ev.id(),
                        ev.occurredOnUtc(),
                        ev.productId(),
                        ev.sku(),
                        ev.name(),
                        ev.unitPrice(),
                        ev.currency(),
                        ev.initialStockQuantity(),
                        ev.reorderThreshold()));
            }
        };

        IDomainEventHandler<ProductPriceUpdatedDomainEvent> onPriceUpdated = new IDomainEventHandler<>() {
            @Override
            public Class<ProductPriceUpdatedDomainEvent> eventType() {
                return ProductPriceUpdatedDomainEvent.class;
            }

            @Override
            public void handle(ProductPriceUpdatedDomainEvent ev) {
                eventBus.publish(new ProductPriceUpdatedIntegrationEvent(
                        ev.id(),
                        ev.occurredOnUtc(),
                        ev.productId(),
                        ev.sku(),
                        ev.previousUnitPrice(),
                        ev.newUnitPrice(),
                        ev.currency()));
            }
        };

        IDomainEventHandler<ProductDiscontinuedDomainEvent> onDiscontinued = new IDomainEventHandler<>() {
            @Override
            public Class<ProductDiscontinuedDomainEvent> eventType() {
                return ProductDiscontinuedDomainEvent.class;
            }

            @Override
            public void handle(ProductDiscontinuedDomainEvent ev) {
                eventBus.publish(new ProductDiscontinuedIntegrationEvent(
                        ev.id(),
                        ev.occurredOnUtc(),
                        ev.productId(),
                        ev.sku()));
            }
        };

        return List.of(onPublished, onPriceUpdated, onDiscontinued);
    }
}
