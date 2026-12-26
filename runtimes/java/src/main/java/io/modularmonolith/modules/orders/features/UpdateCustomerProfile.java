package io.modularmonolith.modules.orders.features;

import io.modularmonolith.common.AppException;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.eventbus.IIntegrationEventHandler;
import io.modularmonolith.modules.orders.features.UpsertCustomer.UpsertCustomerCommand;
import io.modularmonolith.modules.users.contracts.UserProfileUpdatedIntegrationEvent;
import java.util.function.Function;

public final class UpdateCustomerProfile {
    private UpdateCustomerProfile() {
    }

    public static final class UserProfileUpdatedIntegrationEventHandler
            implements IIntegrationEventHandler<UserProfileUpdatedIntegrationEvent> {
        private final Function<UpsertCustomerCommand, Result<Void>> handler;

        public UserProfileUpdatedIntegrationEventHandler(Function<UpsertCustomerCommand, Result<Void>> handler) {
            this.handler = handler;
        }

        @Override
        public Class<UserProfileUpdatedIntegrationEvent> eventType() {
            return UserProfileUpdatedIntegrationEvent.class;
        }

        @Override
        public void handle(UserProfileUpdatedIntegrationEvent ev) {
            Result<Void> r = handler.apply(new UpsertCustomerCommand(
                    ev.userId(), ev.email(), ev.firstName(), ev.lastName(), ev.occurredOnUtc()));
            if (r.isFailure()) {
                throw new AppException("UpsertCustomerCommand", r.error());
            }
        }
    }
}
