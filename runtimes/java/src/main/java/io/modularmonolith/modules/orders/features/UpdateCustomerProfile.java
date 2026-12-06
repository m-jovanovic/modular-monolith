package io.modularmonolith.modules.orders.features;

import io.modularmonolith.common.AppException;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.eventbus.IIntegrationEventHandler;
import io.modularmonolith.modules.orders.database.OrdersDb;
import io.modularmonolith.modules.users.contracts.UserProfileUpdatedIntegrationEvent;
import java.util.UUID;
import java.util.function.Function;

/** The UpdateCustomerProfile use case: its request types, handler, endpoint and event handlers. */
public final class UpdateCustomerProfile {
    private UpdateCustomerProfile() {
    }

    public static record UpdateCustomerProfileCommand(UUID customerId, String firstName, String lastName) {
    }

    public static final class UpdateCustomerProfileCommandHandler {
        private final OrdersDb uow;

        public UpdateCustomerProfileCommandHandler(OrdersDb uow) {
            this.uow = uow;
        }
        public Result<Void> handle(UpdateCustomerProfileCommand cmd) {
            return uow.inTransaction(() -> {
                uow.getCustomerById(cmd.customerId()).ifPresent(c -> {
                    c.updateName(cmd.firstName(), cmd.lastName());
                    uow.update(c);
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
                throw new AppException("UpdateCustomerName", r.error());
            }
        }
    }
}
