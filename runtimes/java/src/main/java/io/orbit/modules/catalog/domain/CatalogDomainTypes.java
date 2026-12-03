package io.orbit.modules.catalog.domain;

import io.orbit.common.domain.DomainError;
import io.orbit.common.domain.IDomainEvent;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

public final class CatalogDomainTypes {
    private CatalogDomainTypes() {
    }

    public enum ProductStatus {
        Draft,
        Active,
        Discontinued
    }

    public record ProductPublishedDomainEvent(
            UUID id,
            Instant occurredOnUtc,
            UUID productId,
            String sku,
            String name,
            BigDecimal unitPrice,
            String currency,
            int initialStockQuantity,
            int reorderThreshold) implements IDomainEvent {
        public ProductPublishedDomainEvent(
                UUID productId,
                String sku,
                String name,
                BigDecimal unitPrice,
                String currency,
                int initialStockQuantity,
                int reorderThreshold,
                Instant occurredOnUtc) {
            this(UUID.randomUUID(), occurredOnUtc, productId, sku, name, unitPrice, currency, initialStockQuantity, reorderThreshold);
        }
    }

    public record ProductPriceUpdatedDomainEvent(
            UUID id,
            Instant occurredOnUtc,
            UUID productId,
            String sku,
            BigDecimal previousUnitPrice,
            BigDecimal newUnitPrice,
            String currency) implements IDomainEvent {
        public ProductPriceUpdatedDomainEvent(
                UUID productId,
                String sku,
                BigDecimal previousUnitPrice,
                BigDecimal newUnitPrice,
                String currency,
                Instant occurredOnUtc) {
            this(UUID.randomUUID(), occurredOnUtc, productId, sku, previousUnitPrice, newUnitPrice, currency);
        }
    }

    public record ProductDiscontinuedDomainEvent(
            UUID id,
            Instant occurredOnUtc,
            UUID productId,
            String sku) implements IDomainEvent {
        public ProductDiscontinuedDomainEvent(UUID productId, String sku, Instant occurredOnUtc) {
            this(UUID.randomUUID(), occurredOnUtc, productId, sku);
        }
    }

    public static final class CatalogErrors {
        public static final DomainError CATEGORY_SLUG_EXISTS =
                DomainError.conflict("Catalog.CategorySlugExists", "A category with the same slug already exists.");
        public static final DomainError NON_POSITIVE_PRICE =
                DomainError.problem("Catalog.NonPositivePrice", "Unit price must be greater than zero.");
        public static final DomainError CANNOT_PUBLISH_DISCONTINUED =
                DomainError.problem("Catalog.CannotPublishDiscontinued", "A discontinued product cannot be republished.");
        public static final DomainError PRODUCT_ALREADY_PUBLISHED =
                DomainError.conflict("Catalog.AlreadyPublished", "Product is already active in the catalog.");
        public static final DomainError CANNOT_MODIFY_DISCONTINUED =
                DomainError.problem("Catalog.ProductDiscontinued", "Discontinued products cannot be modified.");
        public static final DomainError PRODUCT_NOT_ACTIVE_FOR_DISCONTINUE =
                DomainError.problem("Catalog.NotActive", "Only active or draft products can be discontinued.");

        private CatalogErrors() {
        }

        public static DomainError categoryNotFound(UUID id) {
            return DomainError.notFound("Catalog.CategoryNotFound", "Category '" + id + "' was not found.");
        }

        public static DomainError productNotFound(UUID id) {
            return DomainError.notFound("Catalog.ProductNotFound", "Product '" + id + "' was not found.");
        }

        public static DomainError duplicateSku(String sku) {
            return DomainError.conflict("Catalog.DuplicateSku", "A product with SKU '" + sku + "' already exists.");
        }
    }

    public interface ICategoryRepository {
        Optional<Category> getCategoryById(UUID id);

        boolean existsBySlug(String slug);

        void insert(Category category);
    }

    public interface IProductRepository {
        Optional<Product> getProductById(UUID id);

        boolean existsBySku(String sku);

        void insert(Product product);

        void update(Product product);
    }

    public interface ICatalogUnitOfWork {
        <T> T inTransaction(Supplier<T> action);
    }
}
