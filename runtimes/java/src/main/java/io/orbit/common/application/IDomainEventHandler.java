package io.orbit.common.application;

import io.orbit.common.domain.IDomainEvent;

public interface IDomainEventHandler<E extends IDomainEvent> {
    Class<E> eventType();

    void handle(E domainEvent);

    default void handleRaw(IDomainEvent domainEvent) {
        handle(eventType().cast(domainEvent));
    }
}
