package io.orbit.modules.orders.features;

import io.orbit.common.application.ICommand;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.orders.database.CustomerRepository;
import io.orbit.modules.orders.database.OrdersDb;
import io.orbit.modules.orders.domain.customers.Customer;
import io.orbit.modules.users.contracts.UserRegisteredIntegrationEvent;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** The UpsertCustomer use case: its request types, handler, endpoint and event handlers. */
public final class UpsertCustomer {
    private UpsertCustomer() {
    }

    public static record UpsertCustomerCommand(
            UUID customerId,
            String email,
            String firstName,
            String lastName) implements ICommand<Void> {
    }

    public static final class UpsertCustomerCommandHandler {
        private final CustomerRepository customerRepo;
        private final IDateTimeProvider clock;
        private final OrdersDb uow;

        public UpsertCustomerCommandHandler(
                CustomerRepository customerRepo,
                IDateTimeProvider clock,
                OrdersDb uow) {
            this.customerRepo = customerRepo;
            this.clock = clock;
            this.uow = uow;
        }
        public Result<Void> handle(UpsertCustomerCommand cmd) {
            return uow.inTransaction(() -> {
                Optional<Customer> opt = customerRepo.getCustomerById(cmd.customerId());
                if (opt.isEmpty()) {
                    Customer created = Customer.create(
                            cmd.customerId(), cmd.email(), cmd.firstName(), cmd.lastName(), clock.utcNow());
                    customerRepo.insert(created);
                } else {
                    Customer existing = opt.get();
                    existing.updateName(cmd.firstName(), cmd.lastName());
                    customerRepo.update(existing);
                }
                return Result.success();
            });
        }
    }

    public static final class UserRegisteredIntegrationEventHandler
            implements IIntegrationEventHandler<UserRegisteredIntegrationEvent> {
        private final Function<UpsertCustomerCommand, Result<Void>> handler;

        public UserRegisteredIntegrationEventHandler(Function<UpsertCustomerCommand, Result<Void>> handler) {
            this.handler = handler;
        }

        @Override
        public Class<UserRegisteredIntegrationEvent> eventType() {
            return UserRegisteredIntegrationEvent.class;
        }

        @Override
        public void handle(UserRegisteredIntegrationEvent ev) {
            Result<Void> r = handler.apply(new UpsertCustomerCommand(
                    ev.userId(), ev.email(), ev.firstName(), ev.lastName()));
            if (r.isFailure()) {
                throw new OrbitException("UpsertCustomerCommand", r.error());
            }
        }
    }
}
