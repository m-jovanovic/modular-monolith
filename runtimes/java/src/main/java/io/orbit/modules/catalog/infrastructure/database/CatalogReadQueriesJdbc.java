package io.orbit.modules.catalog.infrastructure.database;

import io.orbit.common.application.PagedList;
import io.orbit.modules.catalog.application.abstractions.CategoryRow;
import io.orbit.modules.catalog.application.abstractions.ICatalogReadQueries;
import io.orbit.modules.catalog.application.abstractions.ProductRow;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class CatalogReadQueriesJdbc implements ICatalogReadQueries {
    private final JdbcTemplate jdbc;

    public CatalogReadQueriesJdbc(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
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

    @Override
    public Optional<ProductRow> findProductById(UUID productId) {
        List<ProductRow> rows = jdbc.query(
                "SELECT p.id, p.category_id, c.name AS category_name, p.sku, p.name, p.description, p.unit_price, p.currency, "
                        + "p.weight_grams, p.initial_stock_quantity, p.reorder_threshold, p.status, p.created_at_utc, p.updated_at_utc "
                        + "FROM catalog.products p JOIN catalog.categories c ON c.id = p.category_id WHERE p.id = ?",
                (rs, n) -> mapProductRow(rs),
                productId);
        return rows.stream().findFirst();
    }

    @Override
    public PagedList<ProductRow> searchProducts(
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

        List<ProductRow> items = jdbc.query(
                "SELECT p.id, p.category_id, c.name AS category_name, p.sku, p.name, p.description, p.unit_price, p.currency, "
                        + "p.weight_grams, p.initial_stock_quantity, p.reorder_threshold, p.status, p.created_at_utc, p.updated_at_utc "
                        + "FROM catalog.products p JOIN catalog.categories c ON c.id = p.category_id"
                        + where + " ORDER BY p.created_at_utc DESC LIMIT ? OFFSET ?",
                (rs, n) -> mapProductRow(rs),
                pageParams.toArray());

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
                rs.getInt("initial_stock_quantity"),
                rs.getInt("reorder_threshold"),
                rs.getString("status"),
                rs.getTimestamp("created_at_utc").toInstant(),
                rs.getTimestamp("updated_at_utc").toInstant());
    }
}
