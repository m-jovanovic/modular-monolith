package io.modularmonolith.common.eventbus;

import io.modularmonolith.common.application.DeadLetterItem;
import io.modularmonolith.common.application.EventBusDiagnosticsSnapshot;
import io.modularmonolith.common.application.IEventBus;
import io.modularmonolith.common.application.IEventBusDiagnostics;
import io.modularmonolith.common.application.IIntegrationEvent;
import io.modularmonolith.common.application.TopicSubscriptionTelemetry;
import io.modularmonolith.common.application.TraceContext;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ChannelEventBus implements IEventBus, IEventBusDiagnostics, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(ChannelEventBus.class);

    private record StoredDeadLetter(
            DeadLetterItem item,
            SubscriptionChannel targetChannel,
            IntegrationEventEnvelope envelope) {
    }

    private final TopicSubscriptionRegistry registry;
    private final EventBusOptions options;
    private final ConcurrentHashMap<UUID, StoredDeadLetter> deadLetters = new ConcurrentHashMap<>();
    private final Set<CompletableFuture<Void>> publications = ConcurrentHashMap.newKeySet();
    private final AtomicLong totalPublished = new AtomicLong();
    private final AtomicInteger activeInFlight = new AtomicInteger();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final List<Thread> workerThreads = new ArrayList<>();

    public ChannelEventBus(TopicSubscriptionRegistry registry, EventBusOptions options) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.options = Objects.requireNonNull(options, "options");
    }

    public synchronized void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        List<SubscriptionChannel> channels = registry.ensureFrozen(options.channelCapacity());
        if (channels.isEmpty()) {
            LOG.info("Channel EventBus started with 0 registered topic subscriptions.");
            return;
        }

        long distinctTopics = channels.stream().map(SubscriptionChannel::topicName).distinct().count();
        LOG.info("Channel EventBus started with {} dedicated subscription channels across {} topics.",
                channels.size(), distinctTopics);

        for (SubscriptionChannel channel : channels) {
            Thread worker = Thread.ofVirtual()
                    .name("modular-monolith-bus-" + channel.subscriptionName())
                    .start(() -> consumeLoop(channel));
            workerThreads.add(worker);
        }
    }

    @Override
    public <T extends IIntegrationEvent> void publish(T integrationEvent) {
        Objects.requireNonNull(integrationEvent, "integrationEvent");
        String topicName = TopicSubscriptionRegistry.buildTopicName(integrationEvent.getClass());
        totalPublished.incrementAndGet();

        List<SubscriptionChannel> subscriptions =
                registry.getSubscriptionsForTopic(topicName, options.channelCapacity());
        if (subscriptions.isEmpty()) {
            return;
        }

        Map<String, String> attrs = Map.of(
                "messaging.system", "modular_monolith.channels",
                "messaging.destination.name", topicName,
                "messaging.message.id", integrationEvent.id().toString(),
                "messaging.destination.subscription.count", Integer.toString(subscriptions.size()));

        try (TraceContext.SpanScope span = TraceContext.startSpan(
                "publish " + topicName,
                TraceContext.SpanKind.PRODUCER,
                null,
                attrs)) {
            var envelopes = subscriptions.stream()
                    .map(sub -> new IntegrationEventEnvelope(integrationEvent, topicName,
                            span.context().toTraceParent(), Instant.now(), new CompletableFuture<Void>()))
                    .toList();
            CompletableFuture<Void> allAcknowledged = CompletableFuture.allOf(
                    envelopes.stream().map(IntegrationEventEnvelope::acknowledged).toArray(CompletableFuture<?>[]::new));
            publications.add(allAcknowledged);
            try {
                for (int i = 0; i < subscriptions.size(); i++) {
                    while (running.get()) {
                        if (subscriptions.get(i).queue().offer(envelopes.get(i), 250, TimeUnit.MILLISECONDS)) break;
                    }
                    if (!running.get()) throw new IllegalStateException("Event bus stopped before acknowledging publication.");
                }
                allAcknowledged.get();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted before subscriber acknowledgement.", ex);
            } catch (ExecutionException ex) {
                throw new IllegalStateException("Subscriber did not acknowledge publication.", ex.getCause());
            } finally {
                publications.remove(allAcknowledged);
            }
        }
    }

    private void consumeLoop(SubscriptionChannel subscription) {
        while (running.get()) {
            IntegrationEventEnvelope envelope;
            try {
                envelope = subscription.queue().take();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }

            activeInFlight.incrementAndGet();
            try {
                deliverWithRetry(subscription, envelope);
            } finally {
                activeInFlight.decrementAndGet();
            }
        }
    }

    private void deliverWithRetry(SubscriptionChannel subscription, IntegrationEventEnvelope envelope) {
        int maxAttempts = options.maxDeliveryAttempts();

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            Map<String, String> attrs = Map.of(
                    "messaging.system", "modular_monolith.channels",
                    "messaging.destination.name", subscription.topicName(),
                    "messaging.consumer.group.name", subscription.subscriptionName(),
                    "messaging.message.id", envelope.event().id().toString(),
                    "messaging.delivery.attempt", Integer.toString(attempt));

            try (TraceContext.SpanScope span = TraceContext.startSpan(
                    "process " + subscription.subscriptionName(),
                    TraceContext.SpanKind.CONSUMER,
                    envelope.traceParent(),
                    attrs)) {
                try {
                    subscription.handler().handleRaw(envelope.event());
                    subscription.recordDelivered();
                    deadLetters.remove(deadLetterId(subscription, envelope));
                    envelope.acknowledged().complete(null);
                    return;
                } catch (Exception ex) {
                    span.recordError(ex);
                    if (attempt < maxAttempts) {
                        subscription.recordRetry();
                        long backoffMs = (long) options.initialRetryDelayMs() * (1L << (attempt - 1));
                        LOG.warn("Subscription {} failed processing event {} on attempt {}/{}. Retrying in {}ms.",
                                subscription.subscriptionName(),
                                envelope.event().id(),
                                attempt,
                                maxAttempts,
                                backoffMs,
                                ex);
                        try {
                            Thread.sleep(backoffMs);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            envelope.acknowledged().completeExceptionally(ie);
                            return;
                        }
                    } else {
                        LOG.error("Subscription {} exhausted {} attempts for event {}. Moving to dead-letter queue.",
                                subscription.subscriptionName(),
                                maxAttempts,
                                envelope.event().id(),
                                ex);
                        recordDeadLetter(subscription, envelope, attempt, ex);
                        envelope.acknowledged().completeExceptionally(ex);
                    }
                }
            }
        }
    }

    private static UUID deadLetterId(SubscriptionChannel subscription, IntegrationEventEnvelope envelope) {
        return UUID.nameUUIDFromBytes((subscription.subscriptionName() + ":" + envelope.event().id()).getBytes(StandardCharsets.UTF_8));
    }

    private void recordDeadLetter(
            SubscriptionChannel subscription,
            IntegrationEventEnvelope envelope,
            int attempts,
            Exception ex) {
        subscription.recordDeadLetter();
        UUID id = deadLetterId(subscription, envelope);
        String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        DeadLetterItem item = new DeadLetterItem(
                id,
                envelope.event().id(),
                subscription.topicName(),
                subscription.subscriptionName(),
                msg,
                attempts,
                Instant.now());
        deadLetters.put(id, new StoredDeadLetter(item, subscription, envelope));
    }

    @Override
    public EventBusDiagnosticsSnapshot getSnapshot() {
        List<SubscriptionChannel> channels = registry.ensureFrozen(options.channelCapacity());

        List<TopicSubscriptionTelemetry> subscriptions = channels.stream()
                .map(c -> new TopicSubscriptionTelemetry(
                        c.topicName(),
                        c.eventType().getSimpleName(),
                        c.subscriptionName(),
                        c.handlerTypeName(),
                        c.pendingCount(),
                        c.deliveredCount(),
                        c.retriedCount(),
                        c.deadLetteredCount()))
                .sorted(Comparator.comparing(TopicSubscriptionTelemetry::topicName)
                        .thenComparing(TopicSubscriptionTelemetry::subscriptionName))
                .toList();

        List<DeadLetterItem> dlItems = deadLetters.values().stream()
                .map(StoredDeadLetter::item)
                .sorted(Comparator.comparing(DeadLetterItem::failedAtUtc).reversed())
                .toList();

        long totalDelivered = subscriptions.stream().mapToLong(TopicSubscriptionTelemetry::deliveredCount).sum();
        long totalRetried = subscriptions.stream().mapToLong(TopicSubscriptionTelemetry::retriedCount).sum();
        long totalDeadLettered = subscriptions.stream().mapToLong(TopicSubscriptionTelemetry::deadLetteredCount).sum();

        return new EventBusDiagnosticsSnapshot(
                totalPublished.get(),
                totalDelivered,
                totalRetried,
                totalDeadLettered,
                activeInFlight.get(),
                subscriptions,
                dlItems);
    }

    @Override
    public boolean replayDeadLetter(UUID deadLetterId) {
        StoredDeadLetter stored = deadLetters.remove(deadLetterId);
        if (stored == null) {
            return false;
        }
        try {
            stored.targetChannel().queue().put(stored.envelope());
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public boolean waitForIdle(Duration timeout) {
        List<SubscriptionChannel> channels = registry.ensureFrozen(options.channelCapacity());
        long deadlineNanos = System.nanoTime() + timeout.toNanos();

        while (System.nanoTime() < deadlineNanos) {
            boolean busy = activeInFlight.get() > 0
                    || channels.stream().anyMatch(c -> c.pendingCount() > 0);
            if (!busy) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return false;
                }
                boolean stillIdle = activeInFlight.get() == 0
                        && channels.stream().allMatch(c -> c.pendingCount() == 0);
                if (stillIdle) {
                    return true;
                }
            }
            try {
                Thread.sleep(15);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    @Override
    public synchronized void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        publications.forEach(pending -> pending.completeExceptionally(new IllegalStateException("Event bus stopped.")));
        for (Thread worker : workerThreads) {
            worker.interrupt();
        }
        workerThreads.clear();
    }
}
