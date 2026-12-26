package io.modularmonolith.common.outbox;

import io.modularmonolith.common.domain.IDomainEvent;
import io.modularmonolith.common.telemetry.Metrics;
import io.modularmonolith.common.telemetry.TraceContext;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Dispatches one module's outbox with {@code Outbox__Workers} competing workers. Each batch is claimed with
 * {@code FOR UPDATE SKIP LOCKED}, so several workers (or app instances) never dispatch the same row. A failed
 * row gets its error, a new {@code attempt_count} and a {@code next_attempt_on_utc} (see
 * {@link OutboxOptions#nextAttempt}); after {@code maxAttempts} it stays parked with its last error. Only {@code <EventName>.v1} rows are dispatched.
 *
 * <p>A commit wakes one idle worker, and a worker that claims a full batch wakes one more before it
 * dispatches, so the number of busy workers follows the backlog. Only the first worker also polls every
 * 2 seconds and runs the hourly purge; the others wait for a wake-up, so idle workers add no database load.
 */
public final class OutboxProcessor implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(OutboxProcessor.class);
    private static final int BATCH_SIZE = 25;
    private static final int MAX_ERROR_LENGTH = 1900;
    private static final Duration FALLBACK_POLL = Duration.ofSeconds(2);
    private static final int RETENTION_BATCH_SIZE = 1000;
    private static final Duration RETENTION_INTERVAL = Duration.ofHours(1);

    private record OutboxRow(UUID id, String type, String content, String traceParent, Instant occurredOnUtc,
            int attemptCount) {
    }

    /** What one dispatched message writes back: the handlers that ran, and the error when one failed. */
    private record DispatchOutcome(OutboxRow row, List<String> handlersThatRan, String error) {
    }

    private final String contextName;
    private final String moduleName;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final OutboxWakeupSignal wakeupSignal;
    private final OutboxSerializer serializer;
    private final OutboxActivityTracker activityTracker;
    private final OutboxOptions options;
    private final List<IDomainEventHandler<?>> handlers;
    private final String messagesTable;
    private final String consumersTable;
    private final String completeSql;
    private final List<String> purgeStatements;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final List<Thread> workerThreads = new ArrayList<>();

    public OutboxProcessor(
            String schema,
            String contextName,
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OutboxWakeupSignal wakeupSignal,
            OutboxSerializer serializer,
            OutboxActivityTracker activityTracker,
            OutboxOptions options,
            List<IDomainEventHandler<?>> handlers) {
        this.contextName = contextName;
        this.moduleName = contextName.replaceFirst("DbContext$", "");
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.wakeupSignal = wakeupSignal;
        this.serializer = serializer;
        this.activityTracker = activityTracker;
        this.options = options;
        this.handlers = List.copyOf(handlers);
        this.handlers.forEach(handler -> serializer.registerDomainEvent(handler.eventType()));
        this.messagesTable = ModuleSql.table(schema, "outbox_messages");
        this.consumersTable = ModuleSql.table(schema, "outbox_message_consumers");
        this.completeSql = "WITH handled AS (INSERT INTO " + consumersTable + " (outbox_message_id, name)"
                + " SELECT * FROM unnest(?, ?) ON CONFLICT (outbox_message_id, name) DO NOTHING)"
                + " UPDATE " + messagesTable + " SET processed_on_utc = now(), error = NULL, next_attempt_on_utc = NULL"
                + " WHERE id = ANY(?)";
        this.purgeStatements = List.of(
                purgeSql(messagesTable, consumersTable, "outbox_message_id"),
                purgeSql(ModuleSql.table(schema, "inbox_messages"), ModuleSql.table(schema, "inbox_message_consumers"),
                        "inbox_message_id"));
    }

    /** Deletes one batch of expired processed messages and their consumer rows, returning the count. */
    private static String purgeSql(String messages, String consumers, String foreignKey) {
        return "WITH expired AS (DELETE FROM " + messages + " WHERE id IN ("
                + "SELECT id FROM " + messages + " WHERE processed_on_utc < now() - make_interval(days => ?) "
                + "ORDER BY processed_on_utc LIMIT " + RETENTION_BATCH_SIZE + ") RETURNING id), "
                + "consumers AS (DELETE FROM " + consumers + " WHERE " + foreignKey
                + " IN (SELECT id FROM expired)) SELECT COUNT(*)::int AS deleted FROM expired";
    }

    /** Deletes processed outbox messages and inbox records older than {@code retentionDays}, in batches. */
    public int purgeExpired() {
        if (options.retentionDays() <= 0) {
            return 0;
        }
        int purged = 0;
        for (String sql : purgeStatements) {
            int deleted;
            do {
                Integer count = jdbcTemplate.queryForObject(sql, Integer.class, options.retentionDays());
                deleted = count == null ? 0 : count;
                purged += deleted;
            } while (deleted >= RETENTION_BATCH_SIZE);
        }
        return purged;
    }

    /** Runs the purge when it is due and returns when the next one is due; a failure never stops the loop. */
    long purgeIfDue(long nextPurgeNanos) {
        if (System.nanoTime() - nextPurgeNanos < 0) {
            return nextPurgeNanos;
        }
        try {
            int purged = purgeExpired();
            if (purged > 0) {
                LOG.info("Purged {} expired outbox and inbox messages for {}", purged, contextName);
            }
        } catch (RuntimeException ex) {
            LOG.warn("Purging expired messages failed for {}.", contextName, ex);
        }
        return System.nanoTime() + RETENTION_INTERVAL.toNanos();
    }

    public synchronized void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        for (int worker = 0; worker < options.workers(); worker++) {
            boolean polls = worker == 0;
            workerThreads.add(Thread.ofVirtual()
                    .name("outbox-" + contextName + "-" + worker)
                    .start(() -> runLoop(polls)));
        }
    }

    private void runLoop(boolean polls) {
        long nextPurge = System.nanoTime();
        while (running.get()) {
            try {
                int claimed;
                do {
                    claimed = processBatch();
                } while (claimed == BATCH_SIZE && running.get());
            } catch (Throwable ex) {
                // Any failure, an Error included, ends this cycle only; the worker keeps running.
                if (!running.get()) {
                    break;
                }
                LOG.warn("Outbox cycle for {} failed; will retry.", contextName, ex);
            }
            try {
                if (polls) {
                    nextPurge = purgeIfDue(nextPurge);
                    wakeupSignal.waitForSignalOrTimeout(FALLBACK_POLL);
                } else {
                    wakeupSignal.waitForSignal();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    /** Claims and dispatches one batch; returns how many rows it claimed. */
    public int processBatch() {
        activityTracker.enterBatch();
        try {
            Integer claimed = transactionTemplate.execute(status -> claimAndDispatch());
            return claimed == null ? 0 : claimed;
        } finally {
            activityTracker.exitBatch();
        }
    }

    private int claimAndDispatch() {
        List<OutboxRow> rows = jdbcTemplate.query(
                "SELECT id, type, content, trace_parent, occurred_on_utc, attempt_count FROM " + messagesTable
                        + " WHERE processed_on_utc IS NULL AND attempt_count < ?"
                        + " AND (next_attempt_on_utc IS NULL OR next_attempt_on_utc <= now())"
                        + " ORDER BY occurred_on_utc, id LIMIT ? FOR UPDATE SKIP LOCKED",
                (rs, n) -> new OutboxRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("type"),
                        rs.getString("content"),
                        rs.getString("trace_parent"),
                        rs.getTimestamp("occurred_on_utc").toInstant(),
                        rs.getInt("attempt_count")),
                options.maxAttempts(), BATCH_SIZE);
        if (rows.size() == BATCH_SIZE && options.workers() > 1) {
            // More rows are probably waiting: let one more idle worker claim the next batch meanwhile.
            wakeupSignal.pulse();
        }
        completeBatch(dispatchAll(rows, handledBefore(rows)));
        return rows.size();
    }

    /**
     * The handlers an earlier attempt already ran, per message. Only a retried message can have any: each handler
     * is recorded once it succeeds.
     */
    private Map<UUID, Set<String>> handledBefore(List<OutboxRow> rows) {
        Object[] retried = rows.stream().filter(row -> row.attemptCount() > 0).map(OutboxRow::id).toArray();
        if (retried.length == 0) {
            return Map.of();
        }
        Map<UUID, Set<String>> handled = new HashMap<>();
        jdbcTemplate.query(
                "SELECT outbox_message_id, name FROM " + consumersTable + " WHERE outbox_message_id = ANY(?)",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", retried)),
                (RowCallbackHandler) rs -> handled
                        .computeIfAbsent(rs.getObject("outbox_message_id", UUID.class), id -> new HashSet<>())
                        .add(rs.getString("name")));
        return handled;
    }

    /**
     * Starts the messages in claim order with at most {@code dispatchConcurrency} of them in flight, so 1 finishes
     * each message before it starts the next. The handlers run on their own virtual threads, outside this batch's
     * transaction.
     */
    private List<DispatchOutcome> dispatchAll(List<OutboxRow> rows, Map<UUID, Set<String>> handledBefore) {
        if (rows.isEmpty()) {
            return List.of();
        }
        AtomicInteger next = new AtomicInteger();
        Callable<List<DispatchOutcome>> lane = () -> {
            List<DispatchOutcome> outcomes = new ArrayList<>();
            for (int index = next.getAndIncrement(); index < rows.size(); index = next.getAndIncrement()) {
                OutboxRow row = rows.get(index);
                outcomes.add(dispatch(row, handledBefore.getOrDefault(row.id(), Set.of())));
            }
            return outcomes;
        };
        List<DispatchOutcome> outcomes = new ArrayList<>(rows.size());
        try (ExecutorService lanes = Executors.newVirtualThreadPerTaskExecutor()) {
            int count = Math.min(rows.size(), options.dispatchConcurrency());
            for (Future<List<DispatchOutcome>> done : lanes.invokeAll(Collections.nCopies(count, lane))) {
                outcomes.addAll(done.get());
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Outbox dispatch for " + contextName + " was interrupted.", ex);
        } catch (ExecutionException ex) {
            throw new IllegalStateException("Outbox dispatch for " + contextName + " failed.", ex.getCause());
        }
        return outcomes;
    }

    /**
     * The batch commits or rolls back as one transaction, so what its messages have to write back (the handlers
     * that ran, the messages that are done) is written once at the end instead of after every message.
     */
    private void completeBatch(List<DispatchOutcome> outcomes) {
        List<UUID> processed = new ArrayList<>(outcomes.size());
        List<UUID> handledIds = new ArrayList<>(outcomes.size());
        List<String> handlerNames = new ArrayList<>(outcomes.size());
        for (DispatchOutcome outcome : outcomes) {
            for (String handlerName : outcome.handlersThatRan()) {
                handledIds.add(outcome.row().id());
                handlerNames.add(handlerName);
            }
            if (outcome.error() == null) {
                processed.add(outcome.row().id());
            } else {
                recordFailure(outcome.row(), outcome.error());
            }
        }
        if (!processed.isEmpty()) {
            Metrics.global().add(Metrics.OUTBOX_DISPATCHED, processed.size(), Map.of("context", contextName));
        }
        if (!processed.isEmpty() || !handledIds.isEmpty()) {
            jdbcTemplate.update(completeSql, ps -> {
                Connection connection = ps.getConnection();
                ps.setArray(1, connection.createArrayOf("uuid", handledIds.toArray()));
                ps.setArray(2, connection.createArrayOf("text", handlerNames.toArray()));
                ps.setArray(3, connection.createArrayOf("uuid", processed.toArray()));
            });
        }
    }

    private void recordFailure(OutboxRow row, String error) {
        Metrics.global().add(Metrics.OUTBOX_FAILED, 1, Map.of("context", contextName));
        double ageSeconds = Duration.between(row.occurredOnUtc(), Instant.now()).toMillis() / 1000.0;
        OutboxOptions.NextAttempt next = options.nextAttempt(row.attemptCount(), ageSeconds);
        if (next.attempts() >= options.maxAttempts()) {
            Metrics.global().add(Metrics.OUTBOX_PARKED, 1, Map.of("context", contextName));
            LOG.error("Outbox message {} ({}) in {} exhausted {} attempts and stays parked: {}",
                    row.id(), row.type(), contextName, next.attempts(), error);
        } else {
            LOG.warn("Outbox message {} ({}) in {} failed attempt {}/{}; retrying in {}s: {}",
                    row.id(), row.type(), contextName, next.attempts(), options.maxAttempts(), next.delaySeconds(),
                    error);
        }
        jdbcTemplate.update(
                "UPDATE " + messagesTable + " SET attempt_count = ?, error = ?,"
                        + " next_attempt_on_utc = clock_timestamp() + make_interval(secs => ?) WHERE id = ?",
                next.attempts(), error, next.delaySeconds(), row.id());
    }

    /** The module this outbox belongs to, e.g. {@code Orders}. */
    String moduleName() {
        return moduleName;
    }

    /** Unprocessed messages with at least one failed attempt: parked ones first, then newest first. */
    List<FailedOutboxMessage> failedMessages(int limit) {
        return jdbcTemplate.query(
                "SELECT id, type, occurred_on_utc, attempt_count, next_attempt_on_utc, COALESCE(error, '') AS error FROM "
                        + messagesTable
                        + " WHERE processed_on_utc IS NULL AND attempt_count > 0"
                        + " ORDER BY (attempt_count >= ?) DESC, occurred_on_utc DESC, id DESC LIMIT ?",
                (rs, n) -> {
                    int attempts = rs.getInt("attempt_count");
                    boolean parked = attempts >= options.maxAttempts();
                    Timestamp nextAttempt = rs.getTimestamp("next_attempt_on_utc");
                    return new FailedOutboxMessage(
                            rs.getObject("id", UUID.class),
                            moduleName,
                            rs.getString("type"),
                            rs.getTimestamp("occurred_on_utc").toInstant(),
                            attempts,
                            parked,
                            parked || nextAttempt == null ? null : nextAttempt.toInstant(),
                            rs.getString("error"));
                },
                options.maxAttempts(), limit);
    }

    /**
     * Makes a failed message due now and wakes a worker; {@code false} when there is no such message. The attempt
     * count stays above zero, so the handlers that already ran are still skipped.
     */
    boolean retry(UUID messageId) {
        int updated = jdbcTemplate.update(
                "UPDATE " + messagesTable + " SET attempt_count = LEAST(1, ? - 1), next_attempt_on_utc = NULL"
                        + " WHERE id = ? AND processed_on_utc IS NULL AND attempt_count > 0",
                options.maxAttempts(), messageId);
        if (updated == 0) {
            return false;
        }
        wakeupSignal.pulse();
        return true;
    }

    /** Runs every handler that has not yet handled the row; the outcome carries the error text of one that failed. */
    private DispatchOutcome dispatch(OutboxRow row, Set<String> handledBefore) {
        List<String> handlersThatRan = new ArrayList<>();
        Map<String, String> attrs = Map.of(
                "messaging.outbox.context", contextName,
                "messaging.message.id", row.id().toString(),
                "messaging.domain_event.type", row.type());
        try (TraceContext.SpanScope span = TraceContext.startSpan(
                "outbox.dispatch " + contextName, TraceContext.SpanKind.PRODUCER, row.traceParent(), attrs)) {
            try {
                IDomainEvent domainEvent = serializer.deserializeDomainEvent(
                        row.type(), row.content(), row.id(), row.occurredOnUtc());
                for (IDomainEventHandler<?> handler : handlers) {
                    String handlerName = handler.getClass().getName();
                    if (!handler.eventType().isInstance(domainEvent) || handledBefore.contains(handlerName)) {
                        continue;
                    }
                    handler.handleRaw(domainEvent);
                    handlersThatRan.add(handlerName);
                }
                return new DispatchOutcome(row, handlersThatRan, null);
            } catch (RuntimeException | Error ex) {
                span.recordError(ex);
                String message = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                return new DispatchOutcome(row, handlersThatRan,
                        message.length() > MAX_ERROR_LENGTH ? message.substring(0, MAX_ERROR_LENGTH) : message);
            }
        }
    }

    @Override
    public synchronized void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        workerThreads.forEach(Thread::interrupt);
        workerThreads.clear();
    }
}
