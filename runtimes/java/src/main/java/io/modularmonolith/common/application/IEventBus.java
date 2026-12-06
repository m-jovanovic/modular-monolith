package io.modularmonolith.common.application;

public interface IEventBus {
    <T extends IIntegrationEvent> void publish(T integrationEvent);
}
