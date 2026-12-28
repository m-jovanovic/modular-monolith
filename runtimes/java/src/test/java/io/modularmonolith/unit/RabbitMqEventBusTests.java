package io.modularmonolith.unit;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.GetResponse;
import com.rabbitmq.client.MessageProperties;
import io.modularmonolith.api.SystemEndpoints;
import io.modularmonolith.common.AppEnvironmentConfig;
import io.modularmonolith.common.eventbus.DeadLetterItem;
import io.modularmonolith.common.eventbus.EventBusDiagnostics;
import io.modularmonolith.common.eventbus.EventBusOptions;
import io.modularmonolith.common.eventbus.EventBusSnapshot;
import io.modularmonolith.common.eventbus.EventBusSubscriptions;
import io.modularmonolith.common.eventbus.IIntegrationEvent;
import io.modularmonolith.common.eventbus.RabbitMqEventBus;
import io.modularmonolith.common.eventbus.RabbitMqOptions;
import io.modularmonolith.common.eventbus.SubscriptionDispatcher;
import io.modularmonolith.common.outbox.OutboxDiagnostics;
import io.modularmonolith.common.outbox.OutboxSerializer;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import static io.modularmonolith.unit.TestHandlers.handler;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * The RabbitMQ transport against a real broker ({@code APP_TEST_RABBITMQ_URL}; {@code verify.sh} and CI start one).
 * Every run uses its own exchange and queue names, so reruns against the same broker never see old messages.
 */
class RabbitMqEventBusTests {
    private static final String BROKER_URL = System.getenv("APP_TEST_RABBITMQ_URL");

    public record RabbitProbeIntegrationEvent(UUID id, Instant occurredOnUtc, String payload)
            implements IIntegrationEvent {
    }

    public record UnsubscribedIntegrationEvent(UUID id, Instant occurredOnUtc) implements IIntegrationEvent {
    }

    private static void quietly(Class<?> type, Runnable body) {
        Logger logger = (Logger) org.slf4j.LoggerFactory.getLogger(type);
        Level previous = logger.getLevel();
        logger.setLevel(Level.OFF);
        try {
            body.run();
        } finally {
            logger.setLevel(previous);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "APP_TEST_RABBITMQ_URL", matches = ".+")
    void deliversRetriesDeadLettersAndRejectsUnreadableMessages() throws Exception {
        String prefix = "java-test-" + UUID.randomUUID().toString().substring(0, 8);
        String exchange = prefix + "-events";
        List<String> delivered = new CopyOnWriteArrayList<>();

        EventBusSubscriptions subscriptions = new EventBusSubscriptions();
        subscriptions.subscribe(RabbitProbeIntegrationEvent.class, prefix + ".ok", "OkHandler",
                handler(RabbitProbeIntegrationEvent.class, event -> delivered.add(event.payload())));
        subscriptions.subscribe(RabbitProbeIntegrationEvent.class, prefix + ".fails", "FailingHandler",
                handler(RabbitProbeIntegrationEvent.class, event -> {
                    throw new IllegalStateException("always fails");
                }));

        SubscriptionDispatcher dispatcher = new SubscriptionDispatcher(new EventBusOptions(64, 2, 10));
        RabbitMqEventBus bus = new RabbitMqEventBus(
                new RabbitMqOptions(BROKER_URL, exchange, 4), subscriptions, dispatcher,
                OutboxSerializer.createObjectMapper());
        EventBusDiagnostics diagnostics = new EventBusDiagnostics(bus, subscriptions, dispatcher);
        assertEquals("rabbitmq", bus.transportName());
        RabbitProbeIntegrationEvent early = new RabbitProbeIntegrationEvent(UUID.randomUUID(), Instant.now(), "early");
        assertThrows(IllegalStateException.class, () -> bus.publish(early));

        quietly(SubscriptionDispatcher.class, () -> quietly(RabbitMqEventBus.class, () -> {
            try {
                bus.start();
                bus.start();
                RabbitProbeIntegrationEvent event =
                        new RabbitProbeIntegrationEvent(UUID.randomUUID(), Instant.now(), "order-42");
                bus.publish(event);

                long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
                while ((delivered.isEmpty() || diagnostics.deadLetters().isEmpty()) && System.nanoTime() < deadline) {
                    Thread.sleep(50);
                }
                assertEquals(List.of("order-42"), delivered);
                assertTrue(diagnostics.waitForIdle(Duration.ofSeconds(10)));

                EventBusSnapshot snapshot = diagnostics.snapshot();
                assertEquals("rabbitmq", snapshot.transport());
                assertEquals(1L, snapshot.totalPublished());
                assertEquals(1L, snapshot.totalDelivered());
                assertEquals(1L, snapshot.totalRetried());
                assertEquals(1L, snapshot.totalDeadLettered());
                List<DeadLetterItem> deadLetters = diagnostics.deadLetters();
                assertEquals(1, deadLetters.size());
                assertEquals(prefix + ".fails", deadLetters.getFirst().subscriptionName());

                // The failed delivery is rejected into the broker's dead-letter queue as well.
                try (Connection connection = brokerFactory(BROKER_URL).newConnection("rabbitmq-event-bus-test");
                        Channel channel = connection.createChannel()) {
                    awaitMessageCount(channel, prefix + ".fails.dead-letter", 1);

                    // An unreadable body never reaches the handler: it goes straight to the dead-letter queue.
                    String topic = EventBusSubscriptions.buildTopicName(RabbitProbeIntegrationEvent.class);
                    var unreadable = List.of("{not json", "null", "{}",
                            "{\"id\":\"" + UUID.randomUUID() + "\",\"payload\":\"no timestamp\"}");
                    for (String body : unreadable) {
                        channel.basicPublish(exchange, topic, MessageProperties.PERSISTENT_BASIC,
                                body.getBytes(StandardCharsets.UTF_8));
                    }
                    awaitMessageCount(channel, prefix + ".ok.dead-letter", unreadable.size());
                    awaitMessageCount(channel, prefix + ".fails.dead-letter", unreadable.size() + 1);
                    assertEquals(List.of("order-42"), delivered);

                    assertEquals(0, bus.pendingCount(prefix + ".ok"));
                    assertEquals(0, bus.pendingCount(prefix + ".missing-queue"));

                    deleteTopology(channel, exchange, prefix + ".ok");
                    deleteTopology(channel, exchange, prefix + ".fails");
                }
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            } finally {
                bus.close();
                bus.close();
            }
        }));

        assertThrows(IllegalStateException.class, () -> bus.publish(early));
        assertEquals(0, bus.pendingCount(prefix + ".ok"));
        bus.start();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "APP_TEST_RABBITMQ_URL", matches = ".+")
    void oneQueueIsConsumedConcurrentlyUpToThePrefetchAndEveryDeliveryIsSettledOnItsOwn() throws Exception {
        int concurrency = 4;
        int messages = 2 * concurrency;
        String prefix = "java-test-" + UUID.randomUUID().toString().substring(0, 8);
        String exchange = prefix + "-events";
        String queue = prefix + ".parallel";
        List<String> handled = new CopyOnWriteArrayList<>();
        CountDownLatch prefetchInFlight = new CountDownLatch(concurrency);
        CountDownLatch release = new CountDownLatch(1);

        EventBusSubscriptions subscriptions = new EventBusSubscriptions();
        subscriptions.subscribe(RabbitProbeIntegrationEvent.class, queue, "ParallelHandler",
                handler(RabbitProbeIntegrationEvent.class, event -> {
                    prefetchInFlight.countDown();
                    await(release);
                    if (event.payload().equals("poison")) {
                        throw new IllegalStateException("always fails");
                    }
                    handled.add(event.payload());
                }));

        SubscriptionDispatcher dispatcher = new SubscriptionDispatcher(new EventBusOptions(64, 2, 1, concurrency));
        RabbitMqEventBus bus = new RabbitMqEventBus(
                new RabbitMqOptions(BROKER_URL, exchange, concurrency), subscriptions, dispatcher,
                OutboxSerializer.createObjectMapper());
        EventBusDiagnostics diagnostics = new EventBusDiagnostics(bus, subscriptions, dispatcher);

        quietly(SubscriptionDispatcher.class, () -> {
            try (ExecutorService publishers = Executors.newVirtualThreadPerTaskExecutor()) {
                bus.start();
                // Concurrent publishers: each one waits for the broker's confirm of its own message.
                List<Future<?>> published = new ArrayList<>();
                for (int i = 0; i < messages; i++) {
                    String payload = i == 0 ? "poison" : "message-" + i;
                    published.add(publishers.submit(() -> bus.publish(
                            new RabbitProbeIntegrationEvent(UUID.randomUUID(), Instant.now(), payload))));
                }
                for (Future<?> confirmed : published) {
                    confirmed.get(15, TimeUnit.SECONDS);
                }

                // The broker hands out exactly the prefetch, and all of those are handled at the same time.
                assertTrue(prefetchInFlight.await(15, TimeUnit.SECONDS));
                assertEquals(concurrency, dispatcher.inFlight());
                assertEquals(messages - concurrency, bus.pendingCount(queue));
                assertTrue(handled.isEmpty());

                release.countDown();
                long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
                while ((handled.size() < messages - 1 || diagnostics.deadLetters().isEmpty())
                        && System.nanoTime() < deadline) {
                    Thread.sleep(50);
                }
                assertEquals(messages - 1, handled.size());
                assertEquals(messages - 1, handled.stream().distinct().count());
                assertTrue(diagnostics.waitForIdle(Duration.ofSeconds(10)));
                assertEquals(messages - 1L, diagnostics.snapshot().totalDelivered());
                assertEquals(1L, diagnostics.snapshot().totalDeadLettered());
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            } finally {
                bus.close();
            }
        });

        // Closing returns unacked messages to the queue, so an empty queue means every delivery was acked,
        // and only the failed one was rejected into the dead-letter queue.
        try (Connection connection = brokerFactory(BROKER_URL).newConnection("rabbitmq-event-bus-test");
                Channel channel = connection.createChannel()) {
            awaitMessageCount(channel, queue + ".dead-letter", 1);
            assertEquals(0, channel.messageCount(queue));
            deleteTopology(channel, exchange, queue);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "APP_TEST_RABBITMQ_URL", matches = ".+")
    void handlerErrorReleasesTheOnlyPrefetchSlot() throws Exception {
        String exchange = "java-test-" + UUID.randomUUID();
        String queue = exchange + ".assertion";
        List<String> delivered = new CopyOnWriteArrayList<>();
        EventBusSubscriptions subscriptions = new EventBusSubscriptions();
        subscriptions.subscribe(RabbitProbeIntegrationEvent.class, queue, "TestHandler",
                handler(RabbitProbeIntegrationEvent.class, event -> {
                    if ("poison".equals(event.payload())) {
                        throw new AssertionError("handler invariant failed");
                    }
                    delivered.add(event.payload());
                }));
        try (Connection connection = brokerFactory(BROKER_URL).newConnection("rabbitmq-event-bus-test");
                Channel channel = connection.createChannel()) {
            try (RabbitMqEventBus consumer = bus(BROKER_URL, exchange, subscriptions)) {
                consumer.start();
                consumer.publish(new RabbitProbeIntegrationEvent(UUID.randomUUID(), Instant.now(), "poison"));
                consumer.publish(new RabbitProbeIntegrationEvent(UUID.randomUUID(), Instant.now(), "next"));
                awaitSize(delivered, 1);
                assertEquals(List.of("next"), delivered);
                awaitMessageCount(channel, queue + ".dead-letter", 1);
            } finally {
                deleteTopology(channel, exchange, queue);
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "APP_TEST_RABBITMQ_URL", matches = ".+")
    void publishRequiresARouteOnlyForEventsWithSubscribers() throws Exception {
        String exchange = "java-test-" + UUID.randomUUID();
        String queue = exchange + ".publish";
        String topic = EventBusSubscriptions.buildTopicName(RabbitProbeIntegrationEvent.class);
        List<UUID> delivered = new CopyOnWriteArrayList<>();
        EventBusSubscriptions subscriptions = new EventBusSubscriptions();
        subscriptions.subscribe(RabbitProbeIntegrationEvent.class, queue, "PublishHandler",
                handler(RabbitProbeIntegrationEvent.class, event -> delivered.add(event.id())));
        try (Connection connection = brokerFactory(BROKER_URL).newConnection("rabbitmq-event-bus-test");
                Channel channel = connection.createChannel();
                RabbitMqEventBus bus = bus(BROKER_URL, exchange, subscriptions)) {
            bus.start();
            bus.publish(new UnsubscribedIntegrationEvent(UUID.randomUUID(), Instant.now()));
            RabbitProbeIntegrationEvent message = new RabbitProbeIntegrationEvent(UUID.randomUUID(), Instant.now(), "retry");
            channel.queueUnbind(queue, exchange, topic);
            assertThrows(IllegalStateException.class, () -> bus.publish(message));
            channel.queueBind(queue, exchange, topic);
            bus.publish(message);
            awaitSize(delivered, 1);
            assertEquals(List.of(message.id()), delivered);
            deleteTopology(channel, exchange, queue);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "APP_TEST_RABBITMQ_URL", matches = ".+")
    void failedPublishDropsItsChannelSoTheNextPublishStartsClean() throws Exception {
        String prefix = "java-test-" + UUID.randomUUID().toString().substring(0, 8);
        String exchange = prefix + "-events";
        String queue = prefix + ".publish";
        List<String> delivered = new CopyOnWriteArrayList<>();
        EventBusSubscriptions subscriptions = new EventBusSubscriptions();
        subscriptions.subscribe(RabbitProbeIntegrationEvent.class, queue, "PublishHandler",
                handler(RabbitProbeIntegrationEvent.class, event -> delivered.add(event.payload())));
        SubscriptionDispatcher dispatcher = new SubscriptionDispatcher(new EventBusOptions(64, 2, 1, 1));
        RabbitMqEventBus bus = new RabbitMqEventBus(
                new RabbitMqOptions(BROKER_URL, exchange, 1), subscriptions, dispatcher,
                OutboxSerializer.createObjectMapper());

        try (Connection connection = brokerFactory(BROKER_URL).newConnection("rabbitmq-event-bus-test");
                Channel channel = connection.createChannel()) {
            bus.start();
            bus.publish(new RabbitProbeIntegrationEvent(UUID.randomUUID(), Instant.now(), "before"));

            // Publishing to a missing exchange makes the broker close the publisher's channel.
            channel.exchangeDelete(exchange);
            assertThrows(RuntimeException.class,
                    () -> bus.publish(new RabbitProbeIntegrationEvent(UUID.randomUUID(), Instant.now(), "lost")));

            channel.exchangeDeclare(exchange, "topic", true);
            channel.queueBind(queue, exchange, EventBusSubscriptions.buildTopicName(RabbitProbeIntegrationEvent.class));
            bus.publish(new RabbitProbeIntegrationEvent(UUID.randomUUID(), Instant.now(), "after"));

            awaitSize(delivered, 2);
            assertEquals(List.of("before", "after"), delivered);

            bus.close();
            deleteTopology(channel, exchange, queue);
        } finally {
            bus.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "APP_TEST_RABBITMQ_URL", matches = ".+")
    void redriveMovesDeadLettersBackToTheSubscriptionThatFailedOnly() throws Exception {
        String prefix = "java-test-" + UUID.randomUUID().toString().substring(0, 8);
        String exchange = prefix + "-events";
        String failing = prefix + ".fails";
        String deadLetterQueue = failing + ".dead-letter";
        AtomicBoolean fixed = new AtomicBoolean();
        List<UUID> delivered = new CopyOnWriteArrayList<>();
        List<UUID> recovered = new CopyOnWriteArrayList<>();
        EventBusSubscriptions subscriptions = new EventBusSubscriptions();
        subscriptions.subscribe(RabbitProbeIntegrationEvent.class, prefix + ".ok", "OkHandler",
                handler(RabbitProbeIntegrationEvent.class, event -> delivered.add(event.id())));
        subscriptions.subscribe(RabbitProbeIntegrationEvent.class, failing, "FailingHandler",
                handler(RabbitProbeIntegrationEvent.class, event -> {
                    if (!fixed.get()) {
                        throw new IllegalStateException("fails until it is fixed");
                    }
                    recovered.add(event.id());
                }));
        SubscriptionDispatcher dispatcher = new SubscriptionDispatcher(new EventBusOptions(64, 1, 1));
        RabbitMqEventBus bus = new RabbitMqEventBus(
                new RabbitMqOptions(BROKER_URL, exchange, 4), subscriptions, dispatcher,
                OutboxSerializer.createObjectMapper());
        EventBusDiagnostics diagnostics = new EventBusDiagnostics(bus, subscriptions, dispatcher);
        RabbitProbeIntegrationEvent event = new RabbitProbeIntegrationEvent(UUID.randomUUID(), Instant.now(), "order-42");

        quietly(SubscriptionDispatcher.class, () -> {
            try (Connection connection = brokerFactory(BROKER_URL).newConnection("rabbitmq-event-bus-test");
                    Channel channel = connection.createChannel()) {
                bus.start();
                bus.publish(event);
                awaitMessageCount(channel, deadLetterQueue, 1);
                AMQP.BasicProperties original = peek(channel, deadLetterQueue);
                awaitMessageCount(channel, deadLetterQueue, 1);
                assertEquals(1, diagnostics.snapshot().subscriptions().stream()
                        .filter(s -> s.subscriptionName().equals(failing))
                        .findFirst().orElseThrow().deadLetterQueueMessages());

                // It moves once although it fails again, and comes back unchanged.
                assertEquals(OptionalInt.of(1), diagnostics.redrive(failing));
                awaitDeadLettered(diagnostics, failing, 2);
                awaitMessageCount(channel, deadLetterQueue, 1);
                AMQP.BasicProperties again = peek(channel, deadLetterQueue);
                awaitMessageCount(channel, deadLetterQueue, 1);
                assertEquals(event.id().toString(), again.getMessageId());
                assertEquals(original.getType(), again.getType());
                assertEquals(original.getContentType(), again.getContentType());
                assertEquals(2, again.getDeliveryMode());
                assertEquals(original.getHeaders().get("traceparent").toString(),
                        again.getHeaders().get("traceparent").toString());

                fixed.set(true);
                assertEquals(OptionalInt.of(1), diagnostics.redrive(failing));
                awaitSize(recovered, 1);
                assertTrue(diagnostics.waitForIdle(Duration.ofSeconds(10)));
                assertEquals(List.of(event.id()), recovered);
                assertEquals(List.of(event.id()), delivered, "other subscriptions get no second copy");
                assertTrue(diagnostics.deadLetters().isEmpty());
                assertEquals(0, bus.deadLetterCount(failing));
                assertEquals(OptionalInt.of(0), diagnostics.redrive(failing));

                // Without the subscription's queue a copy would be lost, so the dead letter stays where it is.
                channel.basicPublish(exchange + ".dead-letter", failing, MessageProperties.PERSISTENT_BASIC,
                        "{}".getBytes(StandardCharsets.UTF_8));
                awaitMessageCount(channel, deadLetterQueue, 1);
                channel.queueDelete(failing);
                assertThrows(IllegalStateException.class, () -> diagnostics.redrive(failing));
                assertEquals(1, bus.deadLetterCount(failing));

                bus.close();
                deleteTopology(channel, exchange, prefix + ".ok");
                deleteTopology(channel, exchange, failing);
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            } finally {
                bus.close();
            }
        });
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "APP_TEST_RABBITMQ_URL", matches = ".+")
    void redriveKeepsTheDeadLetterWhenTheQueueDisappearsAfterThePassiveCheck() throws Exception {
        String exchange = "java-test-" + UUID.randomUUID();
        String queue = exchange + ".redrive";
        String source = queue + ".dead-letter";
        EventBusSubscriptions subscriptions = new EventBusSubscriptions();
        subscriptions.subscribe(RabbitProbeIntegrationEvent.class, queue, "ProbeHandler",
                handler(RabbitProbeIntegrationEvent.class, event -> { }));
        try (Connection connection = brokerFactory(BROKER_URL).newConnection("rabbitmq-event-bus-test");
                Channel channel = connection.createChannel();
                BrokerLink link = new BrokerLink(channel, queue);
                RabbitMqEventBus bus = bus(link.url(), exchange, subscriptions)) {
            bus.start();
            bus.publish(new UnsubscribedIntegrationEvent(UUID.randomUUID(), Instant.now()));
            String id = UUID.randomUUID().toString();
            channel.basicPublish("", source, MessageProperties.PERSISTENT_BASIC.builder().messageId(id).build(),
                    "{}".getBytes(StandardCharsets.UTF_8));
            awaitMessageCount(channel, source, 1);

            // The link deletes the destination while forwarding the broker's basic.get reply.
            IllegalStateException error = assertThrows(IllegalStateException.class, () -> bus.redrive(queue));
            assertTrue(error.getCause().getMessage().contains("NO_ROUTE"));
            awaitMessageCount(channel, source, 1);
            assertEquals(id, channel.basicGet(source, true).getProps().getMessageId());
            deleteTopology(channel, exchange, queue);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "APP_TEST_RABBITMQ_URL", matches = ".+")
    void closeLetsTheDeliveryInProgressFinishAndAck() throws Exception {
        String prefix = "java-test-" + UUID.randomUUID().toString().substring(0, 8);
        String queue = prefix + ".close";
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean finished = new AtomicBoolean();
        EventBusSubscriptions subscriptions = new EventBusSubscriptions();
        subscriptions.subscribe(RabbitProbeIntegrationEvent.class, queue, "SlowHandler",
                handler(RabbitProbeIntegrationEvent.class, event -> {
                    entered.countDown();
                    await(release);
                    finished.set(true);
                }));
        RabbitMqEventBus bus = bus(BROKER_URL, prefix + "-events", subscriptions);
        try (Connection connection = brokerFactory(BROKER_URL).newConnection("rabbitmq-event-bus-test");
                Channel channel = connection.createChannel()) {
            bus.start();
            bus.publish(new RabbitProbeIntegrationEvent(UUID.randomUUID(), Instant.now(), "slow"));
            await(entered);
            Thread closing = Thread.ofVirtual().start(bus::close);
            assertFalse(closing.join(Duration.ofMillis(100)), "close waits for the handler");
            release.countDown();
            assertTrue(closing.join(Duration.ofSeconds(10)));

            assertTrue(finished.get());
            assertEquals(0, channel.messageCount(queue), "the message was acked, not returned to the queue");
            deleteTopology(channel, prefix + "-events", queue);
        } finally {
            release.countDown();
            bus.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "APP_TEST_RABBITMQ_URL", matches = ".+")
    void aCanceledConsumerResubscribesOnceWithoutLosingTheConnection() throws Exception {
        String exchange = "java-test-" + UUID.randomUUID();
        String queue = exchange + ".cancel";
        List<String> handled = new CopyOnWriteArrayList<>();
        EventBusSubscriptions subscriptions = new EventBusSubscriptions();
        subscriptions.subscribe(RabbitProbeIntegrationEvent.class, queue, "Handler",
                handler(RabbitProbeIntegrationEvent.class, event -> handled.add(event.payload())));
        try (Connection connection = brokerFactory(BROKER_URL).newConnection("rabbitmq-event-bus-test");
                Channel channel = connection.createChannel()) {
            try (RabbitMqEventBus bus = bus(BROKER_URL, exchange, subscriptions)) {
                bus.start();
                bus.publish(new RabbitProbeIntegrationEvent(UUID.randomUUID(), Instant.now(), "before"));
                awaitSize(handled, 1);

                channel.queueDelete(queue);
                channel.queueDeclare(queue, true, false, false, Map.of(
                        "x-dead-letter-exchange", exchange + ".dead-letter", "x-dead-letter-routing-key", queue));
                long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
                while (channel.consumerCount(queue) == 0 && System.nanoTime() < deadline) {
                    Thread.sleep(50);
                }
                assertEquals(1, channel.consumerCount(queue));
                bus.publish(new RabbitProbeIntegrationEvent(UUID.randomUUID(), Instant.now(), "after"));
                awaitSize(handled, 2);
                assertEquals(List.of("before", "after"), handled);
            }
            assertEquals(0, channel.consumerCount(queue));
            deleteTopology(channel, exchange, queue);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "APP_TEST_RABBITMQ_URL", matches = ".+")
    void aDeliveryCutOffByALostConnectionIsHandledAgainOnceTheBusIsBack() throws Exception {
        String prefix = "java-test-" + UUID.randomUUID().toString().substring(0, 8);
        String queue = prefix + ".reconnect";
        List<String> handled = new CopyOnWriteArrayList<>();
        CountDownLatch firstMayFinish = new CountDownLatch(1);
        EventBusSubscriptions subscriptions = new EventBusSubscriptions();
        subscriptions.subscribe(RabbitProbeIntegrationEvent.class, queue, "InterruptedHandler",
                handler(RabbitProbeIntegrationEvent.class, event -> {
                    handled.add(event.payload());
                    if (handled.size() == 1) {
                        await(firstMayFinish);
                    }
                }));
        quietly(RabbitMqEventBus.class, () -> {
            RabbitMqEventBus bus = null;
            try (BrokerLink link = new BrokerLink();
                    Connection connection = brokerFactory(BROKER_URL).newConnection("rabbitmq-event-bus-test");
                    Channel channel = connection.createChannel()) {
                bus = bus(link.url(), prefix + "-events", subscriptions);
                bus.start();
                bus.publish(new RabbitProbeIntegrationEvent(UUID.randomUUID(), Instant.now(), "interrupted"));
                awaitSize(handled, 1);
                link.cut();
                awaitSize(handled, 2);
                // The first attempt can no longer ack over its old channel. That must not break the bus.
                firstMayFinish.countDown();

                // The outbox does the same: it publishes again until the broker confirms.
                RabbitProbeIntegrationEvent later =
                        new RabbitProbeIntegrationEvent(UUID.randomUUID(), Instant.now(), "later");
                long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
                while (true) {
                    try {
                        bus.publish(later);
                        break;
                    } catch (RuntimeException ex) {
                        assertTrue(System.nanoTime() < deadline, "publishing never recovered: " + ex.getMessage());
                        Thread.sleep(50);
                    }
                }
                awaitSize(handled, 3);
                assertEquals(List.of("interrupted", "interrupted", "later"), handled);
                assertEquals(0, bus.deadLetterCount(queue));
                bus.close();
                assertEquals(0, channel.messageCount(queue));
                deleteTopology(channel, prefix + "-events", queue);
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            } finally {
                firstMayFinish.countDown();
                if (bus != null) {
                    bus.close();
                }
            }
        });
    }

    private static RabbitMqEventBus bus(String url, String exchange, EventBusSubscriptions subscriptions) {
        return new RabbitMqEventBus(new RabbitMqOptions(url, exchange, 1), subscriptions,
                new SubscriptionDispatcher(new EventBusOptions(64, 1, 1)), OutboxSerializer.createObjectMapper());
    }

    private static ConnectionFactory brokerFactory(String url) throws Exception {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setUri(url);
        if (factory.getVirtualHost().isEmpty()) {
            factory.setVirtualHost("/");
        }
        return factory;
    }

    private static void deleteTopology(Channel channel, String exchange, String queue) throws Exception {
        channel.queueDelete(queue);
        channel.queueDelete(queue + ".dead-letter");
        channel.exchangeDelete(exchange);
        channel.exchangeDelete(exchange + ".dead-letter");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for the other side of the test.");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    private static void awaitSize(List<?> list, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (list.size() < expected && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(expected, list.size());
    }

    /** A TCP hop in front of the broker, so a test can cut the connection of the bus. */
    private static final class BrokerLink implements AutoCloseable {
        private final URI broker = URI.create(BROKER_URL);
        private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        private final List<Socket> open = new CopyOnWriteArrayList<>();

        private BrokerLink() throws IOException {
            this(null, null);
        }

        private BrokerLink(Channel admin, String deleteBeforeFirstBody) throws IOException {
            Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        Socket client = server.accept();
                        Socket upstream = new Socket(broker.getHost(), broker.getPort() < 0 ? 5672 : broker.getPort());
                        open.addAll(List.of(client, upstream));
                        pump(client, upstream, null, null);
                        pump(upstream, client, admin, deleteBeforeFirstBody);
                    }
                } catch (IOException closed) {
                    // The test is over.
                }
            });
        }

        private String url() throws URISyntaxException {
            return new URI(broker.getScheme(), broker.getUserInfo(), "127.0.0.1", server.getLocalPort(),
                    broker.getPath(), null, null).toString();
        }

        private static void pump(Socket from, Socket to, Channel admin, String deleteBeforeFirstBody) {
            Thread.ofVirtual().start(() -> {
                try (from; to) {
                    if (admin != null) {
                        DataInputStream input = new DataInputStream(from.getInputStream());
                        OutputStream output = to.getOutputStream();
                        // AMQP 0-9-1 frames have a 7-byte header (type, channel, payload size) and a 1-byte end marker.
                        byte[] header = new byte[7];
                        while (true) {
                            input.readFully(header);
                            if (header[0] == AMQP.FRAME_BODY) {
                                admin.queueDelete(deleteBeforeFirstBody);
                                output.write(header);
                                break;
                            }
                            output.write(header);
                            int size = ByteBuffer.wrap(header, 3, 4).getInt();
                            output.write(input.readNBytes(size + 1));
                        }
                    }
                    from.getInputStream().transferTo(to.getOutputStream());
                } catch (IOException cut) {
                    // Either side went away.
                }
            });
        }

        /** Drops every open connection; new ones are still accepted. */
        private void cut() throws IOException {
            for (Socket socket : open) {
                socket.close();
            }
            open.clear();
        }

        @Override
        public void close() throws IOException {
            server.close();
            cut();
        }
    }

    /** Reads the first message's properties and puts it back. */
    private static AMQP.BasicProperties peek(Channel channel, String queue) throws Exception {
        GetResponse message = channel.basicGet(queue, false);
        channel.basicNack(message.getEnvelope().getDeliveryTag(), false, true);
        return message.getProps();
    }

    private static void awaitDeadLettered(EventBusDiagnostics diagnostics, String subscription, long expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        long count;
        do {
            Thread.sleep(20);
            count = diagnostics.snapshot().subscriptions().stream()
                    .filter(s -> s.subscriptionName().equals(subscription))
                    .findFirst().orElseThrow().deadLetteredCount();
        } while (count < expected && System.nanoTime() < deadline);
        assertEquals(expected, count);
    }

    @Test
    void unreachableBrokerKeepsRetryingInTheBackgroundUntilClosed() throws IOException {
        EventBusSubscriptions subscriptions = new EventBusSubscriptions();
        subscriptions.subscribe(RabbitProbeIntegrationEvent.class, "offline.probe", "OfflineHandler",
                handler(RabbitProbeIntegrationEvent.class, event -> { }));
        SubscriptionDispatcher dispatcher = new SubscriptionDispatcher(new EventBusOptions(64, 2, 10));
        try (ServerSocket offline = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
            offline.setSoTimeout(10_000);
            RabbitMqEventBus bus = new RabbitMqEventBus(
                    new RabbitMqOptions("amqp://guest:guest@127.0.0.1:" + offline.getLocalPort(), "offline-events", 1), subscriptions, dispatcher,
                    OutboxSerializer.createObjectMapper());
            try (bus) {
                quietly(RabbitMqEventBus.class, () -> {
                    bus.start();
                    assertDoesNotThrow(() -> {
                        // Refuse the initial handshake and require a fresh connection from the retry loop.
                        for (int attempt = 0; attempt < 2; attempt++) {
                            try (Socket client = offline.accept()) {
                                client.setSoTimeout(5_000);
                                assertEquals("AMQP", new String(client.getInputStream().readNBytes(4), StandardCharsets.US_ASCII));
                            }
                        }
                    });
                    SystemEndpoints system = new SystemEndpoints(
                            new AppEnvironmentConfig(Map.of("ASPNETCORE_ENVIRONMENT", "Development")), mock(JdbcTemplate.class),
                            List.of(), new EventBusDiagnostics(bus, subscriptions, dispatcher),
                            new OutboxDiagnostics(List.of()), mock(RequestMappingHandlerMapping.class));
                    quietly(SystemEndpoints.class, () -> {
                        ResponseEntity<Object> response = system.redrive("offline.probe");
                        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
                        assertEquals(Map.of(
                                "type", "https://tools.ietf.org/html/rfc7231#section-6.6.4",
                                "title", "General.ServiceUnavailable",
                                "status", 503,
                                "detail", "The message broker is unavailable."
                                        + " Messages that were not moved are still in the dead-letter queue."),
                                response.getBody());
                    });
                    assertEquals(0, bus.pendingCount("offline.probe"));
                    assertEquals(0, bus.deadLetterCount("offline.probe"));
                });
            }
            assertThrows(IllegalStateException.class,
                    () -> bus.publish(new RabbitProbeIntegrationEvent(UUID.randomUUID(), Instant.now(), "late")));
        }
    }

    private static void awaitMessageCount(Channel channel, String queue, long expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        long count = channel.messageCount(queue);
        while (count < expected && System.nanoTime() < deadline) {
            Thread.sleep(50);
            count = channel.messageCount(queue);
        }
        assertEquals(expected, count, "messages in " + queue);
    }
}
