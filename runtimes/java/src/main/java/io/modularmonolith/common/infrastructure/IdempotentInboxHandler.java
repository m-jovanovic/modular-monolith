package io.modularmonolith.common.infrastructure;

import io.modularmonolith.common.application.IIntegrationEvent;
import io.modularmonolith.common.application.IIntegrationEventHandler;
import io.modularmonolith.common.application.TraceContext;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

public final class IdempotentInboxHandler<E extends IIntegrationEvent> implements IIntegrationEventHandler<E> {
    private final IIntegrationEventHandler<E> innerHandler;
    private final String consumerName;
    private final String shortHandlerName;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final OutboxSerializer serializer;
    private final ModuleMessagingSql sql;

    public IdempotentInboxHandler(
            String subscriptionName,
            IIntegrationEventHandler<E> innerHandler,
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxSerializer serializer,
            ModuleMessagingSql sql) {
        this.innerHandler = innerHandler;
        this.consumerName = subscriptionName;
        this.shortHandlerName = innerHandler.getClass().getSimpleName();
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.serializer = serializer;
        this.sql = sql;
    }

    public String shortHandlerName() {
        return shortHandlerName;
    }

    @Override
    public Class<E> eventType() {
        return innerHandler.eventType();
    }

    @Override
    public void handle(E integrationEvent) {
        Map<String, String> attrs = Map.of(
                "messaging.inbox.consumer", consumerName,
                "messaging.message.id", integrationEvent.id().toString());

        try (TraceContext.SpanScope span = TraceContext.startSpan(
                "inbox.consume " + shortHandlerName,
                TraceContext.SpanKind.INTERNAL,
                null,
                attrs)) {
            try {
                transactionTemplate.executeWithoutResult(status -> {
                    int insertedConsumer = jdbcTemplate.update(
                            sql.insertInboxConsumerIfAbsentSql(),
                            integrationEvent.id(),
                            consumerName,
                            integrationEvent.id(),
                            shortHandlerName,
                            "%." + shortHandlerName);
                    if (insertedConsumer == 0) {
                        return;
                    }

                    String payload = serializer.serialize(integrationEvent);
                    jdbcTemplate.update(
                            sql.insertInboxMessageIfAbsentSql(),
                            integrationEvent.id(),
                            integrationEvent.getClass().getName(),
                            payload,
                            Timestamp.from(integrationEvent.occurredOnUtc()),
                            Timestamp.from(Instant.now()));

                    innerHandler.handle(integrationEvent);
                });
            } catch (RuntimeException ex) {
                span.recordError(ex);
                throw ex;
            }
        }
    }
}
