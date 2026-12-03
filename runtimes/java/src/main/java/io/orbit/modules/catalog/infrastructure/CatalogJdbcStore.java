package io.orbit.modules.catalog.infrastructure;

import io.orbit.common.application.PagedList;
import io.orbit.common.infrastructure.ModuleOutboxSupport;
import io.orbit.modules.catalog.application.CatalogContracts.CategoryResponse;
import io.orbit.modules.catalog.application.CatalogContracts.ICatalogReadQueries;
import io.orbit.modules.catalog.application.CatalogContracts.ProductResponse;
import io.orbit.modules.catalog.domain.CatalogDomainTypes.ICategoryRepository;
import io.orbit.modules.catalog.domain.CatalogDomainTypes.IProductRepository;
import io.orbit.modules.catalog.domain.CatalogDomainTypes.ProductStatus;
import io.orbit.modules.catalog.domain.Category;
import io.orbit.modules.catalog.domain.Product;
import io.orbit.modules.catalog.publicapi.ICatalogPublicApi;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

final class CatalogJdbcStore implements ICategoryRepository, IProductRepository, ICatalogReadQueries, ICatalogPublicApi {
    private final JdbcTemplate jdbc;
    private final ModuleOutboxSupport outbox;

    CatalogJdbcStore(JdbcTemplate jdbc, ModuleOutboxSupport outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    @Override
    public Optional<Category> getCategoryById(UUID id) {
        List<Category> rows = jdbc.query(
                "SELECT id, slug, name, description, created_at_utc FROM catalog.categories WHERE id = ?",
                (rs, n) -> Category.rehydrate(
                        rs.getObject("id", UUID.class),
                        rs.getString("slug"),
                        rs.getString("name"),
                        rs.getString("description"),
                        rs.getTimestamp("created_at_utc").toInstant()),
                id);
        return rows.stream().findFirst();
    }

    @Override
    public boolean existsBySlug(String slug) {
        Boolean found = jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM catalog.categories WHERE slug = ?)", Boolean.class, slug);
        return Boolean.TRUE.equals(found);
    }

    @Override
    public void insert(Category c) {
        jdbc.update(
                "INSERT INTO catalog.categories (id, slug, name, description, created_at_utc) VALUES (?, ?, ?, ?, ?)",
                c.id(), c.slug(), c.name(), c.description(), Timestamp.from(c.createdAtUtc()));
        outbox.persistDomainEvents(List.of(c));
    }

    @Override
    public Optional<Product> getProductById(UUID id) {
        List<Product> rows = jdbc.query(
                "SELECT id, category_id, sku, name, description, unit_price, currency, weight_grams, initial_stock_quantity, reorder_threshold, status, created_at_utc, updated_at_utc FROM catalog.products WHERE id = ?",
                (rs, n) -> Product.rehydrate(
                        rs.getObject("id", UUID.class),
                        rs.getObject("category_id", UUID.class),
                        rs.getString("sku"),
                        rs.getString("name"),
                        rs.getString("description"),
                        rs.getBigDecimal("unit_price"),
                        rs.getString("currency"),
                        rs.getInt("weight_grams"),
                        rs.getInt("initial_stock_quantity"),
                        rs.getInt("reorder_threshold"),
                        ProductStatus.valueOf(rs.getString("status")),
                        rs.getTimestamp("created_at_utc").toInstant(),
                        rs.getTimestamp("updated_at_utc").toInstant()),
                id);
        return rows.stream().findFirst();
    }

    @Override
    public boolean existsBySku(String sku) {
        Boolean found = jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM catalog.products WHERE sku = ?)", Boolean.class, sku);
        return Boolean.TRUE.equals(found);
    }

    @Override
    public void insert(Product p) {
        jdbc.update(
                "INSERT INTO catalog.products (id, category_id, sku, name, description, unit_price, currency, weight_grams, initial_stock_quantity, reorder_threshold, status, created_at_utc, updated_at_utc) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                p.id(), p.categoryId(), p.sku(), p.name(), p.description(), p.unitPrice(), p.currency(),
                p.weightGrams(), p.initialStockQuantity(), p.reorderThreshold(), p.status().name(),
                Timestamp.from(p.createdAtUtc()), Timestamp.from(p.updatedAtUtc()));
        outbox.persistDomainEvents(List.of(p));
    }

    @Override
    public void update(Product p) {
        jdbc.update(
                "UPDATE catalog.products SET name = ?, description = ?, unit_price = ?, weight_grams = ?, status = ?, updated_at_utc = ? WHERE id = ?",
                p.name(), p.description(), p.unitPrice(), p.weightGrams(), p.status().name(),
                Timestamp.from(p.updatedAtUtc()), p.id());
        outbox.persistDomainEvents(List.of(p));
    }

    @Override
    public List<CategoryResponse> findAllCategories() {
        return jdbc.query(
                "SELECT c.id, c.slug, c.name, c.description, COUNT(p.id)::int AS product_count, c.created_at_utc "
                        + "FROM catalog.categories c LEFT JOIN catalog.products p ON p.category_id = c.id "
                        + "GROUP BY c.id, c.slug, c.name, c.description, c.created_at_utc ORDER BY c.name ASC",
                (rs, n) -> new CategoryResponse(
                        rs.getObject("id", UUID.class),
                        rs.getString("slug"),
                        rs.getString("name"),
                        rs.getString("description"),
                        rs.getInt("product_count"),
                        rs.getTimestamp("created_at_utc").toInstant()));
    }

    @Override
    public Optional<ProductResponse> findProductById(UUID productId) {
        List<ProductResponse> rows = jdbc.query(
                "SELECT p.id, p.category_id, c.name AS category_name, p.sku, p.name, p.description, p.unit_price, p.currency, "
                        + "p.weight_grams, p.initial_stock_quantity, p.reorder_threshold, p.status, p.created_at_utc, p.updated_at_utc "
                        + "FROM catalog.products p JOIN catalog.categories c ON c.id = p.category_id WHERE p.id = ?",
                (rs, n) -> mapProductResponse(rs),
                productId);
        return rows.stream().findFirst();
    }

    @Override
    public PagedList<ProductResponse> searchProducts(
            String searchPattern,
            UUID categoryId,
            String status,
            int page,
            int pageSize) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (categoryId != null) {
            where.append(" AND p.category_id = ?");
            params.add(categoryId);
        }
        if (status != null) {
            where.append(" AND p.status = ?");
            params.add(status);
        }
        if (searchPattern != null) {
            where.append(" AND (p.name ILIKE ? OR p.sku ILIKE ?)");
            params.add(searchPattern);
            params.add(searchPattern);
        }

        Integer total = jdbc.queryForObject(
                "SELECT COUNT(*)::int FROM catalog.products p" + where,
                Integer.class,
                params.toArray());
        int totalCount = total != null ? total : 0;

        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(pageSize);
        pageParams.add((page - 1) * pageSize);

        List<ProductResponse> items = jdbc.query(
                "SELECT p.id, p.category_id, c.name AS category_name, p.sku, p.name, p.description, p.unit_price, p.currency, "
                        + "p.weight_grams, p.initial_stock_quantity, p.reorder_threshold, p.status, p.created_at_utc, p.updated_at_utc "
                        + "FROM catalog.products p JOIN catalog.categories c ON c.id = p.category_id"
                        + where + " ORDER BY p.created_at_utc DESC LIMIT ? OFFSET ?",
                (rs, n) -> mapProductResponse(rs),
                pageParams.toArray());

        return PagedList.of(items, page, pageSize, totalCount);
    }

    @Override
    public Map<UUID, ProductSnapshot> getActiveProductsByIds(Collection<UUID> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return Map.of();
        }
        UUID[] ids = productIds.toArray(UUID[]::new);
        return jdbc.execute((Connection conn) -> {
            Array sqlArray = conn.createArrayOf("uuid", ids);
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, sku, name, unit_price, currency, weight_grams "
                            + "FROM catalog.products WHERE id = ANY(?) AND status = 'Active'")) {
                ps.setArray(1, sqlArray);
                try (ResultSet rs = ps.executeQuery()) {
                    Map<UUID, ProductSnapshot> map = new LinkedHashMap<>();
                    while (rs.next()) {
                        UUID id = rs.getObject("id", UUID.class);
                        map.put(id, new ProductSnapshot(
                                id,
                                rs.getString("sku"),
                                rs.getString("name"),
                                rs.getBigDecimal("unit_price"),
                                rs.getString("currency"),
                                rs.getInt("weight_grams")));
                    }
                    return map;
                }
            } finally {
                sqlArray.free();
            }
        });
    }

    private static ProductResponse mapProductResponse(ResultSet rs) throws java.sql.SQLException {
        return new ProductResponse(
                rs.getObject("id", UUID.class),
                rs.getObject("category_id", UUID.class),
                rs.getString("category_name"),
                rs.getString("sku"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getBigDecimal("unit_price"),
                rs.getString("currency"),
                rs.getInt("weight_grams"),
                rs.getInt("initial_stock_quantity"),
                rs.getInt("reorder_threshold"),
                rs.getString("status"),
                rs.getTimestamp("created_at_utc").toInstant(),
                rs.getTimestamp("updated_at_utc").toInstant());
    }
}
