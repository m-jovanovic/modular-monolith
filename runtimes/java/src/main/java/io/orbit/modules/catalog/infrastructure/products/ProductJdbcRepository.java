package io.orbit.modules.catalog.infrastructure.products;

import io.orbit.common.infrastructure.ModuleOutboxSupport;
import io.orbit.modules.catalog.domain.products.IProductRepository;
import io.orbit.modules.catalog.domain.products.Product;
import io.orbit.modules.catalog.domain.products.ProductStatus;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class ProductJdbcRepository implements IProductRepository {
    private final JdbcTemplate jdbc;
    private final ModuleOutboxSupport outbox;

    public ProductJdbcRepository(JdbcTemplate jdbc, ModuleOutboxSupport outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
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
}
