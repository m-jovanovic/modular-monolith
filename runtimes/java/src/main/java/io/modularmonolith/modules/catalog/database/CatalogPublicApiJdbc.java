package io.modularmonolith.modules.catalog.database;

import io.modularmonolith.modules.catalog.contracts.ICatalogPublicApi;
import io.modularmonolith.modules.catalog.contracts.ProductSnapshot;
import java.sql.ResultSet;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class CatalogPublicApiJdbc implements ICatalogPublicApi {
    private final JdbcTemplate jdbc;

    public CatalogPublicApiJdbc(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Map<UUID, ProductSnapshot> getActiveProductsByIds(Collection<UUID> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return Map.of();
        }
        UUID[] ids = productIds.toArray(UUID[]::new);
        Map<UUID, ProductSnapshot> map = new LinkedHashMap<>();
        jdbc.query(
                "SELECT id, sku, name, unit_price, currency, weight_grams "
                        + "FROM catalog.products WHERE id = ANY(?) AND status = 'Active'",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", ids)),
                (ResultSet rs) -> {
                    UUID id = rs.getObject("id", UUID.class);
                    map.put(id, new ProductSnapshot(
                            id,
                            rs.getString("sku"),
                            rs.getString("name"),
                            rs.getBigDecimal("unit_price"),
                            rs.getString("currency"),
                            rs.getInt("weight_grams")));
                });
        return map;
    }
}
