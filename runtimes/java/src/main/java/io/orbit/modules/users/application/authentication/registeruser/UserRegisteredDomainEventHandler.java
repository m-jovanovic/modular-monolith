package io.orbit.modules.users.application.authentication.registeruser;

import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.users.application.users.getuser.GetUserQuery;
import io.orbit.modules.users.application.users.getuser.GetUserQueryHandler;
import io.orbit.modules.users.application.users.getuser.UserResponse;
import io.orbit.modules.users.domain.users.UserRegisteredDomainEvent;
import io.orbit.modules.users.integrationevents.UserRegisteredIntegrationEvent;

public final class UserRegisteredDomainEventHandler implements IDomainEventHandler<UserRegisteredDomainEvent> {
    private final GetUserQueryHandler getUserHandler;
    private final IEventBus eventBus;

    public UserRegisteredDomainEventHandler(GetUserQueryHandler getUserHandler, IEventBus eventBus) {
        this.getUserHandler = getUserHandler;
        this.eventBus = eventBus;
    }

    @Override
    public Class<UserRegisteredDomainEvent> eventType() {
        return UserRegisteredDomainEvent.class;
    }

    @Override
    public void handle(UserRegisteredDomainEvent ev) {
        Result<UserResponse> loaded = getUserHandler.handle(new GetUserQuery(ev.userId()));
        if (loaded.isFailure()) {
            throw new OrbitException("GetUserQuery", loaded.error());
        }
        UserResponse u = loaded.value();
        eventBus.publish(new UserRegisteredIntegrationEvent(
                ev.id(), ev.occurredOnUtc(), u.id(), u.email(), u.firstName(), u.lastName()));
    }
}
