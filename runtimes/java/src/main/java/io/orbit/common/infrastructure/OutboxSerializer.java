package io.orbit.common.infrastructure;

import io.orbit.common.domain.IDomainEvent;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamWriteFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;

public final class OutboxSerializer {
    private final ObjectMapper mapper;
    private final Map<String, Class<? extends IDomainEvent>> domainEventTypes = new ConcurrentHashMap<>();

    public OutboxSerializer() {
        this.mapper = createObjectMapper();
    }

    public static ObjectMapper createObjectMapper() {
        return JsonMapper.builder()
                .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
                .build();
    }

    public void registerDomainEvent(Class<? extends IDomainEvent> eventClass) {
        domainEventTypes.put(eventClass.getName(), eventClass);
        domainEventTypes.put(eventClass.getSimpleName(), eventClass);
    }

    public String serialize(Object event) {
        try {
            return mapper.writeValueAsString(event);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize event " + event.getClass().getName(), ex);
        }
    }

    public IDomainEvent deserializeDomainEvent(String typeName, String json) {
        Class<? extends IDomainEvent> target = domainEventTypes.get(typeName);
        if (target == null) {
            throw new IllegalStateException("Unregistered domain event type '" + typeName + "'.");
        }
        try {
            return mapper.readValue(json, target);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to deserialize domain event '" + typeName + "'.", ex);
        }
    }

    public ObjectMapper objectMapper() {
        return mapper;
    }
}
