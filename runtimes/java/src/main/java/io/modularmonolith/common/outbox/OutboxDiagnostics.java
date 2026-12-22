package io.modularmonolith.common.outbox;

import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** The failed messages of every module's outbox, for the system endpoints. */
public final class OutboxDiagnostics {
    private static final int MAX_FAILED_LISTED = 100;

    /** Parked first, then newest first; ids compare as text, which is PostgreSQL's order for uuid. */
    private static final Comparator<FailedOutboxMessage> PARKED_THEN_NEWEST = Comparator
            .comparing(FailedOutboxMessage::isParked)
            .thenComparing(FailedOutboxMessage::occurredOnUtc)
            .thenComparing(m -> m.id().toString())
            .reversed();

    private final List<OutboxProcessor> processors;

    public OutboxDiagnostics(List<OutboxProcessor> processors) {
        this.processors = List.copyOf(processors);
    }

    public List<FailedOutboxMessage> failedMessages() {
        return processors.stream()
                .flatMap(p -> p.failedMessages(MAX_FAILED_LISTED).stream())
                .sorted(PARKED_THEN_NEWEST)
                .limit(MAX_FAILED_LISTED)
                .toList();
    }

    /** {@code false} when the module is unknown or the message is not a failed, unprocessed one. */
    public boolean retry(String module, UUID messageId) {
        return processors.stream()
                .filter(p -> p.moduleName().equalsIgnoreCase(module))
                .findFirst()
                .map(p -> p.retry(messageId))
                .orElse(false);
    }
}
