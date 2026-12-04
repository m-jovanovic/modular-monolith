package io.orbit.modules.users.application.users.updateuserprofile;

import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.modules.users.domain.users.UserProfileUpdatedDomainEvent;
import io.orbit.modules.users.integrationevents.UserProfileUpdatedIntegrationEvent;

public final class UserProfileUpdatedDomainEventHandler
        implements IDomainEventHandler<UserProfileUpdatedDomainEvent> {
    private final IEventBus eventBus;

    public UserProfileUpdatedDomainEventHandler(IEventBus eventBus) {
        this.eventBus = eventBus;
    }

    @Override
    public Class<UserProfileUpdatedDomainEvent> eventType() {
        return UserProfileUpdatedDomainEvent.class;
    }

    @Override
    public void handle(UserProfileUpdatedDomainEvent ev) {
        eventBus.publish(new UserProfileUpdatedIntegrationEvent(
                ev.id(), ev.occurredOnUtc(), ev.userId(), ev.firstName(), ev.lastName()));
    }
}
