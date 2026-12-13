package io.modularmonolith.modules.catalog.database;

import io.modularmonolith.common.PagedList;
import io.modularmonolith.common.SqlFilters;
import java.sql.ResultSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

public final class CatalogReadQueries {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactionTemplate;

    public CatalogReadQueries(JdbcTemplate jdbc, TransactionTemplate transactionTemplate) {
        this.jdbc = jdbc;
        this.transactionTemplate = transactionTemplate;
    }
    public List<CategoryRow> findAllCategories() {
        return jdbc.query(
                "SELECT c.id, c.slug, c.name, c.description, COUNT(p.id)::int AS product_count, c.created_at_utc "
                        + "FROM catalog.categories c LEFT JOIN catalog.products p ON p.category_id = c.id "
                        + "GROUP BY c.id, c.slug, c.name, c.description, c.created_at_utc ORDER BY c.name ASC",
                (rs, n) -> new CategoryRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("slug"),
                        rs.getString("name"),
                        rs.getString("description"),
                        rs.getInt("product_count"),
                        rs.getTimestamp("created_at_utc").toInstant()));
    }
    public Optional<ProductRow> findProductById(UUID productId) {
        List<ProductRow> rows = jdbc.query(
                "SELECT p.id, p.category_id, c.name AS category_name, p.sku, p.name, p.description, p.unit_price, p.currency, "
                        + "p.weight_grams, p.status, p.created_at_utc, p.updated_at_utc "
                        + "FROM catalog.products p JOIN catalog.categories c ON c.id = p.category_id WHERE p.id = ?",
                (rs, n) -> mapProductRow(rs),
                productId);
        return rows.stream().findFirst();
    }
    public PagedList<ProductRow> searchProducts(
            String searchPattern,
            UUID categoryId,
            String status,
            int page,
            int pageSize) {
        if (searchPattern == null) {
            return queryProducts(null, categoryId, status, page, pageSize);
        }
        // The best plan for a text search depends on the term (the trigram indexes for a selective one, a scan
        // for a broad one), so a search is planned for its term instead of reusing a cached plan.
        return transactionTemplate.execute(tx -> {
            jdbc.execute("SET LOCAL plan_cache_mode = force_custom_plan");
            return queryProducts(searchPattern, categoryId, status, page, pageSize);
        });
    }

    private PagedList<ProductRow> queryProducts(
            String searchPattern,
            UUID categoryId,
            String status,
            int page,
            int pageSize) {
        SqlFilters filters = new SqlFilters();
        if (categoryId != null) {
            filters.and("p.category_id = ?", categoryId);
        }
        if (status != null) {
            filters.and("p.status = ?", status);
        }
        if (searchPattern != null) {
            filters.and("(p.name ILIKE ? OR p.sku ILIKE ?)", searchPattern, searchPattern);
        }
        String where = filters.where();

        Integer total = jdbc.queryForObject(
                "SELECT COUNT(*)::int FROM catalog.products p" + where,
                Integer.class,
                filters.args());
        int totalCount = total != null ? total : 0;

        List<ProductRow> items = jdbc.query(
                "SELECT p.id, p.category_id, c.name AS category_name, p.sku, p.name, p.description, p.unit_price, p.currency, "
                        + "p.weight_grams, p.status, p.created_at_utc, p.updated_at_utc "
                        + "FROM catalog.products p JOIN catalog.categories c ON c.id = p.category_id"
                        + where + " ORDER BY p.created_at_utc DESC LIMIT ? OFFSET ?",
                (rs, n) -> mapProductRow(rs),
                filters.args(pageSize, (long) (page - 1) * pageSize));

        return PagedList.of(items, page, pageSize, totalCount);
    }

    private static ProductRow mapProductRow(ResultSet rs) throws java.sql.SQLException {
        return new ProductRow(
                rs.getObject("id", UUID.class),
                rs.getObject("category_id", UUID.class),
                rs.getString("category_name"),
                rs.getString("sku"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getBigDecimal("unit_price"),
                rs.getString("currency"),
                rs.getInt("weight_grams"),
                rs.getString("status"),
                rs.getTimestamp("created_at_utc").toInstant(),
                rs.getTimestamp("updated_at_utc").toInstant());
    }
}
