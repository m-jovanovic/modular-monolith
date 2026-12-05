package io.orbit.modules.orders.features;

import io.orbit.common.application.ICommand;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.orders.database.CustomerRepository;
import io.orbit.modules.orders.database.OrdersDb;
import io.orbit.modules.users.contracts.UserProfileUpdatedIntegrationEvent;
import java.util.UUID;
import java.util.function.Function;

/** The UpdateCustomerProfile use case: its request types, handler, endpoint and event handlers. */
public final class UpdateCustomerProfile {
    private UpdateCustomerProfile() {
    }

    public static record UpdateCustomerProfileCommand(UUID customerId, String firstName, String lastName)
            implements ICommand<Void> {
    }

    public static final class UpdateCustomerProfileCommandHandler {
        private final CustomerRepository customerRepo;
        private final OrdersDb uow;

        public UpdateCustomerProfileCommandHandler(CustomerRepository customerRepo, OrdersDb uow) {
            this.customerRepo = customerRepo;
            this.uow = uow;
        }
        public Result<Void> handle(UpdateCustomerProfileCommand cmd) {
            return uow.inTransaction(() -> {
                customerRepo.getCustomerById(cmd.customerId()).ifPresent(c -> {
                    c.updateName(cmd.firstName(), cmd.lastName());
                    customerRepo.update(c);
                });
                return Result.success();
            });
        }
    }

    public static final class UserProfileUpdatedIntegrationEventHandler
            implements IIntegrationEventHandler<UserProfileUpdatedIntegrationEvent> {
        private final Function<UpdateCustomerProfileCommand, Result<Void>> handler;

        public UserProfileUpdatedIntegrationEventHandler(Function<UpdateCustomerProfileCommand, Result<Void>> handler) {
            this.handler = handler;
        }

        @Override
        public Class<UserProfileUpdatedIntegrationEvent> eventType() {
            return UserProfileUpdatedIntegrationEvent.class;
        }

        @Override
        public void handle(UserProfileUpdatedIntegrationEvent ev) {
            Result<Void> r = handler.apply(new UpdateCustomerProfileCommand(ev.userId(), ev.firstName(), ev.lastName()));
            if (r.isFailure()) {
                throw new OrbitException("UpdateCustomerName", r.error());
            }
        }
    }
}
