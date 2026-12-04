package io.orbit.modules.orders.application.customers.upsertcustomer;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.users.integrationevents.UserRegisteredIntegrationEvent;

public final class UserRegisteredIntegrationEventHandler
        implements IIntegrationEventHandler<UserRegisteredIntegrationEvent> {
    private final ICommandHandler<UpsertCustomerCommand, Void> handler;

    public UserRegisteredIntegrationEventHandler(ICommandHandler<UpsertCustomerCommand, Void> handler) {
        this.handler = handler;
    }

    @Override
    public Class<UserRegisteredIntegrationEvent> eventType() {
        return UserRegisteredIntegrationEvent.class;
    }

    @Override
    public void handle(UserRegisteredIntegrationEvent ev) {
        Result<Void> r = handler.handle(new UpsertCustomerCommand(
                ev.userId(), ev.email(), ev.firstName(), ev.lastName()));
        if (r.isFailure()) {
            throw new OrbitException("UpsertCustomerCommand", r.error());
        }
    }
}
