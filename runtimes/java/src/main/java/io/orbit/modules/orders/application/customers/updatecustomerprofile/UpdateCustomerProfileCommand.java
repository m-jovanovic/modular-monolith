package io.orbit.modules.orders.application.customers.updatecustomerprofile;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record UpdateCustomerProfileCommand(UUID customerId, String firstName, String lastName)
        implements ICommand<Void> {
}
