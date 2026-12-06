package io.modularmonolith.modules.catalog.features;

import io.modularmonolith.common.application.ICommand;
import io.modularmonolith.common.application.IDateTimeProvider;
import io.modularmonolith.common.application.ValidationSupport;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.domain.ValidationDomainError;
import io.modularmonolith.common.presentation.ApiResults;
import io.modularmonolith.common.presentation.RequirePermission;
import io.modularmonolith.modules.catalog.database.CatalogDb;
import io.modularmonolith.modules.catalog.database.CategoryRepository;
import io.modularmonolith.modules.catalog.database.ProductRepository;
import io.modularmonolith.modules.catalog.domain.categories.CategoryErrors;
import io.modularmonolith.modules.catalog.domain.products.Product;
import io.modularmonolith.modules.catalog.domain.products.ProductErrors;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** The CreateProduct use case: its request types, handler, endpoint and event handlers. */
public final class CreateProduct {
    private CreateProduct() {
    }

    public static record CreateProductCommand(
            UUID categoryId,
            String sku,
            String name,
            String description,
            BigDecimal unitPrice,
            String currency,
            int weightGrams,
            int initialStockQuantity,
            int reorderThreshold,
            boolean publishImmediately) implements ICommand<UUID> {
    }

    public static final class CreateProductCommandHandler {
        private static final Pattern CODE_PATTERN = Pattern.compile("^[a-zA-Z0-9-]+$");

        private final CategoryRepository categoryRepo;
        private final ProductRepository productRepo;
        private final IDateTimeProvider clock;
        private final CatalogDb uow;

        public CreateProductCommandHandler(
                CategoryRepository categoryRepo,
                ProductRepository productRepo,
                IDateTimeProvider clock,
                CatalogDb uow) {
            this.categoryRepo = categoryRepo;
            this.productRepo = productRepo;
            this.clock = clock;
            this.uow = uow;
        }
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

    @RestController
    public static final class CreateProductEndpoint {
        public record NewSkuPayload(
                UUID categoryId,
                String sku,
                String name,
                String description,
                BigDecimal unitPrice,
                String currency,
                int weightGrams,
                Integer initialStockQuantity,
                Integer reorderThreshold,
                Boolean publishImmediately) {
        }

        private final CreateProductCommandHandler createProductHandler;

        public CreateProductEndpoint(CreateProductCommandHandler createProductHandler) {
            this.createProductHandler = createProductHandler;
        }

        @PostMapping("/api/catalog/products")
        @RequirePermission("catalog:modify")
        public ResponseEntity<Object> draftOrPublishSku(@RequestBody NewSkuPayload p) {
            CreateProductCommand cmd = new CreateProductCommand(
                    p.categoryId(),
                    p.sku(),
                    p.name(),
                    p.description() != null ? p.description() : "",
                    p.unitPrice(),
                    p.currency() != null ? p.currency() : "USD",
                    p.weightGrams(),
                    p.initialStockQuantity() != null ? p.initialStockQuantity() : 0,
                    p.reorderThreshold() != null ? p.reorderThreshold() : 5,
                    p.publishImmediately() == null || p.publishImmediately());
            return createProductHandler.handle(cmd)
                    .match(id -> ApiResults.created("/api/catalog/products/" + id, Map.of("productId", id)), ApiResults::problem);
        }
    }
}
