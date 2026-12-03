package io.orbit.common.infrastructure;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.orbit.common.domain.IDomainEvent;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class OutboxSerializer {
    private final ObjectMapper mapper;
    private final Map<String, Class<? extends IDomainEvent>> domainEventTypes = new ConcurrentHashMap<>();

    public OutboxSerializer() {
        this.mapper = createObjectMapper();
    }

    public static ObjectMapper createObjectMapper() {
        ObjectMapper om = new ObjectMapper();
        om.registerModule(new JavaTimeModule());
        om.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        om.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        om.enable(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN);
        return om;
    }

    public void registerDomainEvent(Class<? extends IDomainEvent> eventClass) {
        domainEventTypes.put(eventClass.getName(), eventClass);
        domainEventTypes.put(eventClass.getSimpleName(), eventClass);
    }

    public String serialize(Object event) {
        try {
            return mapper.writeValueAsString(event);
        } catch (JsonProcessingException ex) {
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
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to deserialize domain event '" + typeName + "'.", ex);
        }
    }

    public ObjectMapper objectMapper() {
        return mapper;
    }
}
