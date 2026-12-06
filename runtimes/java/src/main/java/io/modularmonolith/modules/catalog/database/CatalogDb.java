package io.modularmonolith.modules.catalog.database;

import io.modularmonolith.common.outbox.ModuleOutboxSupport;
import io.modularmonolith.modules.catalog.domain.categories.Category;
import io.modularmonolith.modules.catalog.domain.products.Product;
import io.modularmonolith.modules.catalog.domain.products.ProductStatus;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** The catalog module's database: its transaction boundary, aggregate persistence and outbox writes. */
public final class CatalogDb {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactionTemplate;
    private final ModuleOutboxSupport outbox;

    public CatalogDb(JdbcTemplate jdbc, TransactionTemplate transactionTemplate, ModuleOutboxSupport outbox) {
        this.jdbc = jdbc;
        this.transactionTemplate = transactionTemplate;
        this.outbox = outbox;
    }

    public <T> T inTransaction(Supplier<T> action) {
        return transactionTemplate.execute(status -> action.get());
    }

    // ---- Category ----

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
    public boolean existsBySlug(String slug) {
        Boolean found = jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM catalog.categories WHERE slug = ?)", Boolean.class, slug);
        return Boolean.TRUE.equals(found);
    }
    public void insert(Category c) {
        jdbc.update(
                "INSERT INTO catalog.categories (id, slug, name, description, created_at_utc) VALUES (?, ?, ?, ?, ?)",
                c.id(), c.slug(), c.name(), c.description(), Timestamp.from(c.createdAtUtc()));
        outbox.persistDomainEvents(List.of(c));
    }

    // ---- Product ----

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
    public boolean existsBySku(String sku) {
        Boolean found = jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM catalog.products WHERE sku = ?)", Boolean.class, sku);
        return Boolean.TRUE.equals(found);
    }
    public void insert(Product p) {
        jdbc.update(
                "INSERT INTO catalog.products (id, category_id, sku, name, description, unit_price, currency, weight_grams, initial_stock_quantity, reorder_threshold, status, created_at_utc, updated_at_utc) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                p.id(), p.categoryId(), p.sku(), p.name(), p.description(), p.unitPrice(), p.currency(),
                p.weightGrams(), p.initialStockQuantity(), p.reorderThreshold(), p.status().name(),
                Timestamp.from(p.createdAtUtc()), Timestamp.from(p.updatedAtUtc()));
        outbox.persistDomainEvents(List.of(p));
    }
    public void update(Product p) {
        jdbc.update(
                "UPDATE catalog.products SET name = ?, description = ?, unit_price = ?, weight_grams = ?, status = ?, updated_at_utc = ? WHERE id = ?",
                p.name(), p.description(), p.unitPrice(), p.weightGrams(), p.status().name(),
                Timestamp.from(p.updatedAtUtc()), p.id());
        outbox.persistDomainEvents(List.of(p));
    }
}
