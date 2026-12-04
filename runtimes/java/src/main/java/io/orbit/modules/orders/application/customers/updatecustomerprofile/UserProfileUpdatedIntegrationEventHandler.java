package io.orbit.modules.orders.application.customers.updatecustomerprofile;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.users.integrationevents.UserProfileUpdatedIntegrationEvent;

public final class UserProfileUpdatedIntegrationEventHandler
        implements IIntegrationEventHandler<UserProfileUpdatedIntegrationEvent> {
    private final ICommandHandler<UpdateCustomerProfileCommand, Void> handler;

    public UserProfileUpdatedIntegrationEventHandler(ICommandHandler<UpdateCustomerProfileCommand, Void> handler) {
        this.handler = handler;
    }

    @Override
    public Class<UserProfileUpdatedIntegrationEvent> eventType() {
        return UserProfileUpdatedIntegrationEvent.class;
    }

    @Override
    public void handle(UserProfileUpdatedIntegrationEvent ev) {
        Result<Void> r = handler.handle(new UpdateCustomerProfileCommand(ev.userId(), ev.firstName(), ev.lastName()));
        if (r.isFailure()) {
            throw new OrbitException("UpdateCustomerName", r.error());
        }
    }
}
