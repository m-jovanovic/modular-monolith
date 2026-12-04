package io.orbit.modules.orders.application.customers.upsertcustomer;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record UpsertCustomerCommand(
        UUID customerId,
        String email,
        String firstName,
        String lastName) implements ICommand<Void> {
}
