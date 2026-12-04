package io.orbit.modules.catalog.infrastructure.categories;

import io.orbit.common.infrastructure.ModuleOutboxSupport;
import io.orbit.modules.catalog.domain.categories.Category;
import io.orbit.modules.catalog.domain.categories.ICategoryRepository;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class CategoryJdbcRepository implements ICategoryRepository {
    private final JdbcTemplate jdbc;
    private final ModuleOutboxSupport outbox;

    public CategoryJdbcRepository(JdbcTemplate jdbc, ModuleOutboxSupport outbox) {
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
}
