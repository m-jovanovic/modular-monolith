package io.modularmonolith.common.infrastructure;

import io.modularmonolith.common.domain.IDomainEvent;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamWriteFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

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
        String name = eventClass.getSimpleName();
        String qualified = eventClass.getName();
        String dotnetName = qualified.replaceFirst("^io\\.", "");
        String module = dotnetName.split("\\.")[2];
        for (String alias : new String[] { name, wireName(eventClass), qualified, dotnetName, module + "." + name,
                dotnetName.replace(".inventory.domain.reservations.", ".inventory.domain.stock.") }) {
            domainEventTypes.put(alias.toLowerCase(Locale.ROOT), eventClass);
        }
    }

    public static String wireName(Class<? extends IDomainEvent> eventClass) {
        return eventClass.getSimpleName() + ".v1";
    }

    public String serialize(Object event) {
        try {
            return mapper.writeValueAsString(event);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize event " + event.getClass().getName(), ex);
        }
    }

    public IDomainEvent deserializeDomainEvent(String typeName, String json) {
        return deserializeDomainEvent(typeName, json, null, null);
    }

    public IDomainEvent deserializeDomainEvent(String typeName, String json, UUID rowId, Instant rowTime) {
        Class<? extends IDomainEvent> target = domainEventTypes.get(typeName.toLowerCase(Locale.ROOT));
        if (target == null) {
            throw new IllegalStateException("Unregistered domain event type '" + typeName + "'.");
        }
        try {
            ObjectNode payload = mapper.readValue(json, ObjectNode.class);
            if (!payload.hasNonNull("id") && rowId != null) payload.put("id", rowId.toString());
            if (!payload.hasNonNull("occurredOnUtc") && rowTime != null) payload.put("occurredOnUtc", rowTime.toString());
            return mapper.treeToValue(payload, target);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to deserialize domain event '" + typeName + "'.", ex);
        }
    }

    public ObjectMapper objectMapper() {
        return mapper;
    }
}
