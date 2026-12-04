package io.orbit.modules.orders.infrastructure.customers;

import io.orbit.common.infrastructure.ModuleOutboxSupport;
import io.orbit.modules.orders.domain.customers.Customer;
import io.orbit.modules.orders.domain.customers.ICustomerRepository;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class CustomerJdbcRepository implements ICustomerRepository {
    private final JdbcTemplate jdbc;
    private final ModuleOutboxSupport outbox;

    public CustomerJdbcRepository(JdbcTemplate jdbc, ModuleOutboxSupport outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    @Override
    public Optional<Customer> getCustomerById(UUID id) {
        List<Customer> rows = jdbc.query(
                "SELECT id, email, first_name, last_name, created_at_utc FROM orders.customers WHERE id = ?",
                (rs, n) -> Customer.rehydrate(
                        rs.getObject("id", UUID.class),
                        rs.getString("email"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getTimestamp("created_at_utc").toInstant()),
                id);
        return rows.stream().findFirst();
    }

    @Override
    public void insert(Customer c) {
        jdbc.update(
                "INSERT INTO orders.customers (id, email, first_name, last_name, created_at_utc) VALUES (?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING",
                c.id(), c.email(), c.firstName(), c.lastName(), Timestamp.from(c.createdAtUtc()));
        outbox.persistDomainEvents(List.of(c));
    }

    @Override
    public void update(Customer c) {
        jdbc.update(
                "UPDATE orders.customers SET first_name = ?, last_name = ? WHERE id = ?",
                c.firstName(), c.lastName(), c.id());
        outbox.persistDomainEvents(List.of(c));
    }
}
