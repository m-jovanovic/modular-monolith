package io.modularmonolith.unit;

import io.modularmonolith.common.eventbus.IIntegrationEvent;
import io.modularmonolith.common.eventbus.IIntegrationEventHandler;
import java.util.function.Consumer;

final class TestHandlers {
    private TestHandlers() {
    }

    static <T extends IIntegrationEvent> IIntegrationEventHandler<T> handler(Class<T> type, Consumer<T> body) {
        return new IIntegrationEventHandler<>() {
            @Override
            public Class<T> eventType() {
                return type;
            }

            @Override
            public void handle(T event) {
                body.accept(event);
            }
        };
    }
}
