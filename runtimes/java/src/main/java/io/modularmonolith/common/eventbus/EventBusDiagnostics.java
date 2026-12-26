package io.modularmonolith.common.eventbus;

import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.eventbus.EventBusSubscriptions.Subscription;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;

/** Read model over the dispatcher and the selected transport, for the system endpoints and tests. */
public final class EventBusDiagnostics {
    /**
     * How long a snapshot waits for the broker. The web console reads the snapshot before it shows anything, so a
     * broker that hangs must not hold it up.
     */
    private static final long QUEUE_DEPTH_TIMEOUT_MS = 2_000;

    private record QueueDepths(int pending, int deadLetters) {
        private static final QueueDepths UNKNOWN = new QueueDepths(0, 0);
    }

    private final IEventBus eventBus;
    private final EventBusSubscriptions subscriptions;
    private final SubscriptionDispatcher dispatcher;
    private CompletableFuture<Map<String, QueueDepths>> depthRead;

    public EventBusDiagnostics(IEventBus eventBus, EventBusSubscriptions subscriptions, SubscriptionDispatcher dispatcher) {
        this.eventBus = eventBus;
        this.subscriptions = subscriptions;
        this.dispatcher = dispatcher;
    }

    public String transportName() {
        return eventBus.transportName();
    }

    public EventBusSnapshot snapshot() {
        Map<String, QueueDepths> depths = queueDepths();
        List<TopicSubscriptionTelemetry> rows = subscriptions.all().stream()
                .map(s -> new TopicSubscriptionTelemetry(
                        s.topicName(),
                        s.eventType().getSimpleName(),
                        s.name(),
                        s.handlerTypeName(),
                        depths.getOrDefault(s.name(), QueueDepths.UNKNOWN).pending(),
                        s.delivered(),
                        s.retried(),
                        s.deadLettered(),
                        depths.getOrDefault(s.name(), QueueDepths.UNKNOWN).deadLetters()))
                .sorted(Comparator.comparing(TopicSubscriptionTelemetry::topicName)
                        .thenComparing(TopicSubscriptionTelemetry::subscriptionName))
                .toList();
        return new EventBusSnapshot(
                eventBus.transportName(),
                dispatcher.published(),
                rows.stream().mapToLong(TopicSubscriptionTelemetry::deliveredCount).sum(),
                rows.stream().mapToLong(TopicSubscriptionTelemetry::retriedCount).sum(),
                rows.stream().mapToLong(TopicSubscriptionTelemetry::deadLetteredCount).sum(),
                dispatcher.inFlight(),
                rows);
    }

    /**
     * Snapshots share a read that is still running, so a broker that hangs collects only one. Without an answer in
     * time there are no depths, which count as zero, as they do while the broker is unreachable.
     */
    private Map<String, QueueDepths> queueDepths() {
        try {
            return currentDepthRead().get(QUEUE_DEPTH_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            return Map.of();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Map.of();
        } catch (ExecutionException ex) {
            throw new IllegalStateException("Reading the queue depths failed.", ex.getCause());
        }
    }

    private synchronized CompletableFuture<Map<String, QueueDepths>> currentDepthRead() {
        if (depthRead == null || depthRead.isDone()) {
            depthRead = readQueueDepths();
        }
        return depthRead;
    }

    /** Asks for every queue at the same time, because each answer takes round trips to the broker. */
    private CompletableFuture<Map<String, QueueDepths>> readQueueDepths() {
        Map<String, CompletableFuture<QueueDepths>> reads = subscriptions.all().stream()
                .collect(Collectors.toMap(Subscription::name, s -> depthOf(s, eventBus::pendingCount)
                        .thenCombine(depthOf(s, eventBus::deadLetterCount), QueueDepths::new)));
        return CompletableFuture.allOf(reads.values().toArray(CompletableFuture[]::new))
                .thenApply(done -> reads.entrySet().stream()
                        .collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue().join())));
    }

    private static CompletableFuture<Integer> depthOf(Subscription subscription, ToIntFunction<String> depth) {
        return CompletableFuture.supplyAsync(
                () -> depth.applyAsInt(subscription.name()), task -> Thread.ofVirtual().start(task));
    }

    public List<DeadLetterItem> deadLetters() {
        return dispatcher.deadLetters();
    }

    /**
     * Runs a dead letter's handler again in this process. Empty when no dead letter has that id; a failure when
     * the handler used up its attempts again.
     */
    public Optional<Result<Void>> replayDeadLetter(UUID deadLetterId) {
        return dispatcher.replay(deadLetterId, eventBus.transportName());
    }

    /** Moves a subscription's broker dead letters back to its queue. Empty when no subscription has that name. */
    public OptionalInt redrive(String subscriptionName) {
        return subscriptions.byName(subscriptionName) == null
                ? OptionalInt.empty()
                : OptionalInt.of(eventBus.redrive(subscriptionName));
    }

    public boolean waitForIdle(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (isIdle()) {
                sleep(20);
                if (isIdle()) {
                    return true;
                }
            }
            sleep(15);
        }
        return false;
    }

    private boolean isIdle() {
        if (dispatcher.inFlight() > 0) {
            return false;
        }
        for (Subscription s : subscriptions.all()) {
            if (eventBus.pendingCount(s.name()) > 0) {
                return false;
            }
        }
        return true;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
