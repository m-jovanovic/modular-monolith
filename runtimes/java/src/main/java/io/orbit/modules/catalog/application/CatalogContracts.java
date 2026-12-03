package io.orbit.modules.catalog.application;

import io.orbit.common.application.ICommand;
import io.orbit.common.application.IQuery;
import io.orbit.common.application.PagedList;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class CatalogContracts {
    private CatalogContracts() {
    }

    public record CategoryResponse(
            UUID id,
            String slug,
            String name,
            String description,
            int productCount,
            Instant createdAtUtc) {
    }

    public record ProductResponse(
            UUID id,
            UUID categoryId,
            String categoryName,
            String sku,
            String name,
            String description,
            BigDecimal unitPrice,
            String currency,
            int weightGrams,
            int initialStockQuantity,
            int reorderThreshold,
            String status,
            Instant createdAtUtc,
            Instant updatedAtUtc) {
    }

    public record CreateCategoryCommand(String slug, String name, String description) implements ICommand<UUID> {
    }

    public record CreateProductCommand(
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

    public record PublishProductCommand(UUID productId) implements ICommand<Void> {
    }

    public record UpdateProductDetailsCommand(
            UUID productId,
            String name,
            String description,
            int weightGrams) implements ICommand<Void> {
    }

    public record UpdateProductPriceCommand(UUID productId, BigDecimal unitPrice) implements ICommand<Void> {
    }

    public record DiscontinueProductCommand(UUID productId) implements ICommand<Void> {
    }

    public record GetCategoriesQuery() implements IQuery<List<CategoryResponse>> {
    }

    public record GetProductByIdQuery(UUID productId) implements IQuery<ProductResponse> {
    }

    public record SearchProductsQuery(
            String searchTerm,
            UUID categoryId,
            String status,
            int page,
            int pageSize) implements IQuery<PagedList<ProductResponse>> {
    }

    public interface ICatalogReadQueries {
        List<CategoryResponse> findAllCategories();

        Optional<ProductResponse> findProductById(UUID productId);

        PagedList<ProductResponse> searchProducts(
                String searchPattern,
                UUID categoryId,
                String status,
                int page,
                int pageSize);
    }
}
