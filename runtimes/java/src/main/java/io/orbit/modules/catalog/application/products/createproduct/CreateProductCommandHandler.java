package io.orbit.modules.catalog.application.products.createproduct;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.modules.catalog.domain.abstractions.ICatalogUnitOfWork;
import io.orbit.modules.catalog.domain.categories.CategoryErrors;
import io.orbit.modules.catalog.domain.categories.ICategoryRepository;
import io.orbit.modules.catalog.domain.products.IProductRepository;
import io.orbit.modules.catalog.domain.products.Product;
import io.orbit.modules.catalog.domain.products.ProductErrors;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

public final class CreateProductCommandHandler implements ICommandHandler<CreateProductCommand, UUID> {
    private static final Pattern CODE_PATTERN = Pattern.compile("^[a-zA-Z0-9-]+$");

    private final ICategoryRepository categoryRepo;
    private final IProductRepository productRepo;
    private final IDateTimeProvider clock;
    private final ICatalogUnitOfWork uow;

    public CreateProductCommandHandler(
            ICategoryRepository categoryRepo,
            IProductRepository productRepo,
            IDateTimeProvider clock,
            ICatalogUnitOfWork uow) {
        this.categoryRepo = categoryRepo;
        this.productRepo = productRepo;
        this.clock = clock;
        this.uow = uow;
    }

    @Override
    public Result<UUID> handle(CreateProductCommand cmd) {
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
                return Result.failure(CategoryErrors.notFound(cmd.categoryId()));
            }
            if (productRepo.existsBySku(normalizedSku)) {
                return Result.failure(ProductErrors.duplicateSku(normalizedSku));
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
}
