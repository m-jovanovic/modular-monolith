package io.orbit.modules.orders.domain.customers;

import java.util.Optional;
import java.util.UUID;

public interface ICustomerRepository {
    Optional<Customer> getCustomerById(UUID id);

    void insert(Customer customer);

    void update(Customer customer);
}
