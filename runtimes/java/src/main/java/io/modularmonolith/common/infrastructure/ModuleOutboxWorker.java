package io.modularmonolith.common.infrastructure;

import io.modularmonolith.common.application.IDomainEventHandler;
import io.modularmonolith.common.application.TraceContext;
import io.modularmonolith.common.domain.IDomainEvent;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

public final class ModuleOutboxWorker implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(ModuleOutboxWorker.class);
    private static final int BATCH_SIZE = 25;
    private static final Duration FALLBACK_POLL = Duration.ofSeconds(2);

    private record OutboxRow(
            UUID id,
            String type,
            String content,
            String traceParent,
            Instant occurredOnUtc) {
    }

    private final String contextName;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final OutboxWakeupSignal wakeupSignal;
    private final OutboxSerializer serializer;
    private final OutboxActivityTracker activityTracker;
    private final ModuleMessagingSql sql;
    private final List<IDomainEventHandler<?>> handlers;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Map<UUID, Instant> retryAfter = new ConcurrentHashMap<>();
    private Thread workerThread;

    public ModuleOutboxWorker(
            String contextName,
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxWakeupSignal wakeupSignal,
            OutboxSerializer serializer,
            OutboxActivityTracker activityTracker,
            ModuleMessagingSql sql,
            List<IDomainEventHandler<?>> handlers) {
        this.contextName = contextName;
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.wakeupSignal = wakeupSignal;
        this.serializer = serializer;
        this.activityTracker = activityTracker;
        this.sql = sql;
        this.handlers = List.copyOf(handlers);
    }

    public synchronized void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        workerThread = Thread.ofVirtual()
                .name("modular-monolith-outbox-" + contextName)
                .start(this::runLoop);
    }

    private void runLoop() {
        while (running.get()) {
            try {
                int processed;
                do {
                    processed = processBatch();
                } while (processed == BATCH_SIZE && running.get());
            } catch (Exception ex) {
                if (!running.get()) {
                    break;
                }
                LOG.warn("Outbox poll cycle for {} encountered an error; will retry.", contextName, ex);
            }

            try {
                wakeupSignal.waitForSignalOrTimeout(FALLBACK_POLL);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    public int processBatch() {
        activityTracker.enterBatch();
        try {
            Instant now = Instant.now();
            retryAfter.values().removeIf(until -> !until.isAfter(now));
            String deferredIds = retryAfter.keySet().stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
            List<OutboxRow> rows = jdbcTemplate.query(
                    sql.selectPendingOutboxSql(),
                    (rs, rowNum) -> new OutboxRow(
                            rs.getObject("id", UUID.class),
                            rs.getString("type"),
                            rs.getString("content"),
                            rs.getString("trace_parent"),
                            rs.getTimestamp("occurred_on_utc").toInstant()),
                    deferredIds, BATCH_SIZE);

            if (rows.isEmpty()) {
                return 0;
            }

            for (OutboxRow row : rows) {
                dispatchSingle(row);
            }
            return rows.size();
        } finally {
            activityTracker.exitBatch();
        }
    }

    private void dispatchSingle(OutboxRow row) {
        Map<String, String> attrs = Map.of(
                "messaging.outbox.context", contextName,
                "messaging.message.id", row.id().toString(),
                "messaging.domain_event.type", row.type());

        try (TraceContext.SpanScope span = TraceContext.startSpan(
                "outbox.dispatch " + contextName,
                TraceContext.SpanKind.PRODUCER,
                row.traceParent(),
                attrs)) {
            String errorText = null;
            try {
                IDomainEvent domainEvent = serializer.deserializeDomainEvent(row.type(), row.content(), row.id(), row.occurredOnUtc());
                for (IDomainEventHandler<?> handler : handlers) {
                    if (!handler.eventType().isInstance(domainEvent)) {
                        continue;
                    }
                    String handlerName = handler.getClass().getName();
                    Boolean alreadyHandled = jdbcTemplate.queryForObject(
                            sql.checkOutboxConsumerSql(),
                            Boolean.class,
                            row.id(),
                            handlerName);
                    if (Boolean.TRUE.equals(alreadyHandled)) {
                        continue;
                    }

                    handler.handleRaw(domainEvent);
                    jdbcTemplate.update(sql.insertOutboxConsumerSql(), row.id(), handlerName);
                }
            } catch (Exception ex) {
                retryAfter.put(row.id(), Instant.now().plusSeconds(30));
                span.recordError(ex);
                String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                errorText = msg.length() > 2000 ? msg.substring(0, 2000) : msg;
                LOG.error("Failed processing outbox message {} ({}) in {}.",
                        row.id(), row.type(), contextName, ex);
            }

            final String finalError = errorText;
            transactionTemplate.executeWithoutResult(status -> jdbcTemplate.update(
                    sql.markOutboxProcessedSql(),
                    finalError == null ? Timestamp.from(Instant.now()) : null,
                    finalError,
                    row.id()));
        }
    }

    @Override
    public synchronized void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (workerThread != null) {
            workerThread.interrupt();
            workerThread = null;
        }
    }
}
