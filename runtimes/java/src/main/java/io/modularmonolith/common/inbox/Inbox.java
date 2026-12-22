package io.modularmonolith.common.inbox;

import io.modularmonolith.common.eventbus.EventBusSubscriptions;
import io.modularmonolith.common.eventbus.IIntegrationEvent;
import io.modularmonolith.common.eventbus.IIntegrationEventHandler;
import io.modularmonolith.common.outbox.ModuleSql;
import io.modularmonolith.common.outbox.OutboxSerializer;
import io.modularmonolith.common.telemetry.TraceContext;
import java.sql.Timestamp;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Idempotent consumption for one module. A delivery first claims {@code (event id, subscription)} with
 * {@code INSERT ... ON CONFLICT DO NOTHING} in the handler's own transaction: a duplicate (or a concurrent
 * redelivery, which blocks on the same key) inserts nothing and is skipped, and a failing handler rolls
 * the claim back so the next delivery runs it again. The same statement records the message when the claim is
 * new.
 */
public final class Inbox {
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final OutboxSerializer serializer;
    private final String claimSql;

    public Inbox(String schema, JdbcTemplate jdbcTemplate, TransactionTemplate transactionTemplate,
            OutboxSerializer serializer) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.serializer = serializer;
        this.claimSql = "WITH claim AS (INSERT INTO " + ModuleSql.table(schema, "inbox_message_consumers")
                + " (inbox_message_id, name) VALUES (?, ?) ON CONFLICT DO NOTHING RETURNING inbox_message_id),"
                + " record AS (INSERT INTO " + ModuleSql.table(schema, "inbox_messages")
                + " (id, type, content, occurred_on_utc, processed_on_utc)"
                + " SELECT inbox_message_id, CAST(? AS text), CAST(? AS jsonb), CAST(? AS timestamptz), now()"
                + " FROM claim ON CONFLICT (id) DO NOTHING)"
                + " SELECT EXISTS (SELECT 1 FROM claim)";
    }

    /** Subscribes {@code handler} under {@code subscriptionName}, wrapped in the claim-first inbox. */
    public <E extends IIntegrationEvent> void subscribe(
            EventBusSubscriptions subscriptions,
            String subscriptionName,
            IIntegrationEventHandler<E> handler) {
        subscriptions.subscribe(
                handler.eventType(),
                subscriptionName,
                handler.getClass().getSimpleName(),
                new Consumer<>(subscriptionName, handler));
    }

    /** Runs {@code handler} unless {@code subscriptionName} already consumed the event. True when it ran. */
    public <E extends IIntegrationEvent> boolean consume(
            String subscriptionName, E event, IIntegrationEventHandler<E> handler) {
        Map<String, String> attrs = Map.of(
                "messaging.inbox.consumer", subscriptionName,
                "messaging.message.id", event.id().toString());
        try (TraceContext.SpanScope span = TraceContext.startSpan(
                "inbox.consume " + subscriptionName, TraceContext.SpanKind.INTERNAL, null, attrs)) {
            try {
                Boolean ran = transactionTemplate.execute(status -> {
                    Boolean claimed = jdbcTemplate.queryForObject(
                            claimSql,
                            Boolean.class,
                            event.id(),
                            subscriptionName,
                            EventBusSubscriptions.buildTopicName(event.getClass()),
                            serializer.serialize(event),
                            Timestamp.from(event.occurredOnUtc()));
                    if (!Boolean.TRUE.equals(claimed)) {
                        return false;
                    }
                    handler.handle(event);
                    return true;
                });
                return Boolean.TRUE.equals(ran);
            } catch (RuntimeException ex) {
                span.recordError(ex);
                throw ex;
            }
        }
    }

    private final class Consumer<E extends IIntegrationEvent> implements IIntegrationEventHandler<E> {
        private final String subscriptionName;
        private final IIntegrationEventHandler<E> inner;

        Consumer(String subscriptionName, IIntegrationEventHandler<E> inner) {
            this.subscriptionName = subscriptionName;
            this.inner = inner;
        }

        @Override
        public Class<E> eventType() {
            return inner.eventType();
        }

        @Override
        public void handle(E event) {
            consume(subscriptionName, event, inner);
        }
    }
}
