package io.modularmonolith.common.eventbus;

import io.modularmonolith.common.eventbus.EventBusSubscriptions.Subscription;
import io.modularmonolith.common.telemetry.TraceContext;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * In-process transport: one bounded {@link LinkedBlockingQueue} per subscription, routed by topic (no
 * broadcast), read by {@code EventBus__ConsumerConcurrency} consumers. {@link #publish} returns once every
 * subscriber handled the event; a dead-lettered delivery fails the publish and the outbox message stays
 * pending for a later retry, as does a delivery that is not handled within {@link #DEFAULT_DELIVERY_TIMEOUT}.
 */
public final class InMemoryEventBus implements IEventBus {
    private static final Logger LOG = LoggerFactory.getLogger(InMemoryEventBus.class);

    /**
     * How long a publish waits for its subscribers before it fails the outbox attempt. Far longer than any
     * handler takes, it only stops a worker (and its claimed rows) from waiting forever on a stuck delivery.
     */
    public static final Duration DEFAULT_DELIVERY_TIMEOUT = Duration.ofMinutes(2);

    static final String TRANSPORT_NAME = "in-memory";

    private record Envelope(IIntegrationEvent event, String traceParent, CompletableFuture<Boolean> handled) {
    }

    private final EventBusSubscriptions subscriptions;
    private final SubscriptionDispatcher dispatcher;
    private final int channelCapacity;
    private final int consumerConcurrency;
    private final Duration deliveryTimeout;
    private final Map<String, LinkedBlockingQueue<Envelope>> queues = new HashMap<>();
    private final Set<CompletableFuture<Boolean>> pending = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final List<Thread> workers = new ArrayList<>();

    public InMemoryEventBus(
            EventBusSubscriptions subscriptions,
            SubscriptionDispatcher dispatcher,
            int channelCapacity,
            int consumerConcurrency) {
        this(subscriptions, dispatcher, channelCapacity, consumerConcurrency, DEFAULT_DELIVERY_TIMEOUT);
    }

    public InMemoryEventBus(
            EventBusSubscriptions subscriptions,
            SubscriptionDispatcher dispatcher,
            int channelCapacity,
            int consumerConcurrency,
            Duration deliveryTimeout) {
        this.subscriptions = Objects.requireNonNull(subscriptions, "subscriptions");
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
        this.channelCapacity = Math.max(16, channelCapacity);
        this.consumerConcurrency = Math.max(1, consumerConcurrency);
        this.deliveryTimeout = Objects.requireNonNull(deliveryTimeout, "deliveryTimeout");
    }

    public InMemoryEventBus(EventBusSubscriptions subscriptions, SubscriptionDispatcher dispatcher, int channelCapacity) {
        this(subscriptions, dispatcher, channelCapacity, EventBusOptions.DEFAULT_CONSUMER_CONCURRENCY);
    }

    @Override
    public String transportName() {
        return TRANSPORT_NAME;
    }

    @Override
    public synchronized void start() {
        if (stopped.get() || running.get()) {
            return;
        }
        var frozen = subscriptions.freeze();
        for (Subscription subscription : frozen) {
            queues.put(subscription.name(), new LinkedBlockingQueue<>(channelCapacity));
        }
        running.set(true);
        for (Subscription subscription : frozen) {
            LinkedBlockingQueue<Envelope> queue = queues.get(subscription.name());
            for (int consumer = 0; consumer < consumerConcurrency; consumer++) {
                workers.add(Thread.ofVirtual()
                        .name("event-bus-" + subscription.name() + "-" + consumer)
                        .start(() -> consume(subscription, queue)));
            }
        }
        LOG.info("In-memory event bus started with {} subscriptions and {} consumers each.",
                queues.size(), consumerConcurrency);
    }

    @Override
    public void publish(IIntegrationEvent event) {
        Objects.requireNonNull(event, "event");
        if (stopped.get()) {
            throw new IllegalStateException("The event bus is stopped.");
        }
        if (!running.get()) {
            throw new IllegalStateException("The event bus has not started.");
        }
        String topic = EventBusSubscriptions.buildTopicName(event.getClass());
        List<Subscription> targets = subscriptions.forTopic(topic);
        dispatcher.recordPublished(topic);
        Map<String, String> attrs = Map.of(
                "messaging.system", transportName(),
                "messaging.destination.name", topic,
                "messaging.message.id", event.id().toString(),
                "messaging.destination.subscription.count", Integer.toString(targets.size()));
        try (TraceContext.SpanScope span = TraceContext.startSpan(
                "publish " + topic, TraceContext.SpanKind.PRODUCER, null, attrs)) {
            List<CompletableFuture<Boolean>> handled = new ArrayList<>(targets.size());
            long deadline = System.nanoTime() + deliveryTimeout.toNanos();
            try {
                for (Subscription target : targets) {
                    CompletableFuture<Boolean> done = new CompletableFuture<>();
                    pending.add(done);
                    handled.add(done);
                    Envelope envelope = new Envelope(event, span.context().toTraceParent(), done);
                    LinkedBlockingQueue<Envelope> queue = queues.get(target.name());
                    while (true) {
                        if (stopped.get()) {
                            throw new IllegalStateException("The event bus stopped before delivering " + event.id());
                        }
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0) {
                            throw new TimeoutException("Subscription queue is full: " + target.name());
                        }
                        if (queue.offer(envelope, Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(250)), TimeUnit.NANOSECONDS)) {
                            break;
                        }
                    }
                }
                for (CompletableFuture<Boolean> done : handled) {
                    if (!done.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                        throw new IllegalStateException("A subscriber of '" + topic + "' dead-lettered event "
                                + event.id() + "; the outbox message stays pending.");
                    }
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while publishing " + event.id(), ex);
            } catch (ExecutionException ex) {
                throw new IllegalStateException("The event bus stopped before delivering " + event.id(), ex.getCause());
            } catch (TimeoutException ex) {
                throw new IllegalStateException("A subscriber of '" + topic + "' did not handle event " + event.id()
                        + " within " + deliveryTimeout + "; the outbox message stays pending.", ex);
            } finally {
                handled.forEach(pending::remove);
            }
        }
    }

    private void consume(Subscription subscription, LinkedBlockingQueue<Envelope> queue) {
        while (running.get()) {
            Envelope envelope;
            try {
                envelope = queue.take();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
            boolean ok = false;
            try {
                ok = dispatcher.deliver(subscription, envelope.event(), envelope.traceParent(), transportName());
            } catch (Throwable ex) {
                // An Error from a handler must neither end this consumer nor leave the publisher waiting.
                LOG.error("Subscription {} failed event {} unexpectedly.",
                        subscription.name(), envelope.event().id(), ex);
            } finally {
                envelope.handled().complete(ok);
            }
        }
    }

    @Override
    public synchronized int pendingCount(String subscriptionName) {
        LinkedBlockingQueue<Envelope> queue = queues.get(subscriptionName);
        return queue == null ? 0 : queue.size();
    }

    /** Zero: a failed event stays in the publisher's outbox. */
    @Override
    public int deadLetterCount(String subscriptionName) {
        return 0;
    }

    /** Has nothing to move, see {@link #deadLetterCount}. */
    @Override
    public int redrive(String subscriptionName) {
        return 0;
    }

    @Override
    public synchronized void close() {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        running.set(false);
        pending.forEach(p -> p.completeExceptionally(new IllegalStateException("The event bus stopped.")));
        workers.forEach(Thread::interrupt);
        workers.clear();
    }
}
