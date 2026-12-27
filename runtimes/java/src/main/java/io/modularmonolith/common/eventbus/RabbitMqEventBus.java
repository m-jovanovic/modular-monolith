package io.modularmonolith.common.eventbus;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.BuiltinExchangeType;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.DeliverCallback;
import com.rabbitmq.client.GetResponse;
import com.rabbitmq.client.MessageProperties;
import io.modularmonolith.common.eventbus.EventBusSubscriptions.Subscription;
import io.modularmonolith.common.telemetry.TraceContext;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

/**
 * RabbitMQ transport.
 * <ul>
 * <li>One durable topic exchange ({@code EventBus__RabbitMq__Exchange}); the routing key is the topic.</li>
 * <li>One durable queue per subscription, named after it, bound to its topic.</li>
 * <li>Failed deliveries (after in-process retries) are rejected into {@code {subscription}.dead-letter}
 * through the direct exchange {@code {exchange}.dead-letter}.</li>
 * </ul>
 * Messages are camelCase JSON with {@code message_id}, {@code type} = topic and a W3C {@code traceparent}
 * header. {@link #publish} returns once the broker confirms the message.
 *
 * <p>Every queue is consumed with prefetch {@code EventBus__ConsumerConcurrency} and each delivery runs on
 * its own virtual thread, so up to that many are handled at the same time; each is acked on its own once
 * its handler returned. An AMQP channel must not be shared by publishing threads, so every concurrent
 * publisher borrows its own confirm channel and returns it for the next one.
 */
public final class RabbitMqEventBus implements IEventBus {
    private static final Logger LOG = LoggerFactory.getLogger(RabbitMqEventBus.class);
    private static final long CONNECT_WAIT_MS = 10_000;
    private static final long RECONNECT_DELAY_MS = 2_000;

    private final RabbitMqOptions options;
    private final EventBusSubscriptions subscriptions;
    private final SubscriptionDispatcher dispatcher;
    private final ObjectMapper mapper;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final CountDownLatch connected = new CountDownLatch(1);
    private final ExecutorService consumerExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private record Consumer(Channel channel, String tag) {
    }

    private final List<Consumer> consumers = new ArrayList<>();
    private final ConcurrentLinkedQueue<Publisher> idlePublishers = new ConcurrentLinkedQueue<>();
    private volatile Connection connection;
    private Thread connector;

    public RabbitMqEventBus(
            RabbitMqOptions options,
            EventBusSubscriptions subscriptions,
            SubscriptionDispatcher dispatcher,
            ObjectMapper mapper) {
        this.options = Objects.requireNonNull(options, "options");
        this.subscriptions = Objects.requireNonNull(subscriptions, "subscriptions");
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
    }

    @Override
    public String transportName() {
        return "rabbitmq";
    }

    private String deadLetterExchange() {
        return options.exchange() + ".dead-letter";
    }

    private static String deadLetterQueue(String subscriptionName) {
        return subscriptionName + ".dead-letter";
    }

    /** Connects in the background, retrying every 2 s until the broker answers. */
    @Override
    public synchronized void start() {
        if (stopped.get() || !started.compareAndSet(false, true)) {
            return;
        }
        subscriptions.freeze();
        connector = Thread.ofVirtual().name("event-bus-rabbitmq-connect").start(this::connectUntilReady);
    }

    private void connectUntilReady() {
        while (!stopped.get()) {
            try {
                connect();
                connected.countDown();
                LOG.info("RabbitMQ event bus connected with {} subscriptions.", subscriptions.all().size());
                return;
            } catch (Exception ex) {
                LOG.warn("RabbitMQ is unreachable; retrying in {}ms: {}", RECONNECT_DELAY_MS, ex.getMessage());
                closeQuietly();
                try {
                    Thread.sleep(RECONNECT_DELAY_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void connect() throws Exception {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setUri(options.connectionString());
        if (factory.getVirtualHost() == null || factory.getVirtualHost().isEmpty()) {
            // "amqp://host:5672/" names the empty vhost; treat it as the default "/" like the other runtimes.
            factory.setVirtualHost("/");
        }
        factory.setAutomaticRecoveryEnabled(true);
        factory.setTopologyRecoveryEnabled(true);
        factory.setNetworkRecoveryInterval(RECONNECT_DELAY_MS);
        factory.setSharedExecutor(consumerExecutor);
        Connection conn = factory.newConnection("modular-monolith");
        connection = conn;

        Channel publish = conn.createChannel();
        declareTopology(publish, subscriptions.all());
        idlePublishers.offer(new Publisher(publish));

        for (Subscription subscription : subscriptions.all()) {
            consume(conn, subscription, false);
        }
    }

    private void consume(Connection conn, Subscription subscription, boolean recovering) throws IOException {
        Channel channel = conn.createChannel();
        try {
            if (recovering) {
                declareTopology(channel, List.of(subscription));
            }
            channel.basicQos(options.consumerConcurrency());
            // The client hands one channel's deliveries to its callback one at a time, so each delivery moves
            // to its own virtual thread; the prefetch keeps at most consumerConcurrency of them unacked.
            DeliverCallback onDelivery = (tag, delivery) ->
                    consumerExecutor.execute(() -> handleDelivery(channel, subscription, delivery));
            synchronized (consumers) {
                if (stopped.get() || conn != connection) {
                    channel.abort();
                    return;
                }
                String tag = channel.basicConsume(subscription.name(), false, onDelivery,
                        ignored -> onCancel(conn, channel, subscription));
                consumers.add(new Consumer(channel, tag));
            }
        } catch (IOException | RuntimeException ex) {
            channel.abort();
            throw ex;
        }
    }

    // A server-side basic.cancel leaves the connection open. Automatic network recovery won't run.
    private void onCancel(Connection conn, Channel channel, Subscription subscription) {
        synchronized (consumers) {
            if (stopped.get() || !consumers.removeIf(consumer -> consumer.channel() == channel)) {
                return;
            }
            consumerExecutor.execute(() -> recoverConsumer(conn, channel, subscription));
        }
    }

    private void recoverConsumer(Connection conn, Channel channel, Subscription subscription) {
        LOG.warn("RabbitMQ canceled the consumer of {}. Retrying in {}ms.", subscription.name(), RECONNECT_DELAY_MS);
        try {
            channel.abort(); // Forget the old consumer before the client can replay it on reconnect.
        } catch (IOException ex) {
            LOG.debug("Could not close the canceled consumer channel.", ex);
        }
        while (!stopped.get() && conn == connection) {
            try {
                Thread.sleep(RECONNECT_DELAY_MS);
                if (!stopped.get() && conn == connection) {
                    consume(conn, subscription, true);
                }
                return;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException | RuntimeException ex) {
                LOG.warn("Could not restore consumer of {}: {}", subscription.name(), ex.getMessage());
            }
        }
    }

    private void declareTopology(Channel channel, List<Subscription> targets) throws IOException {
        channel.exchangeDeclare(options.exchange(), BuiltinExchangeType.TOPIC, true);
        channel.exchangeDeclare(deadLetterExchange(), BuiltinExchangeType.DIRECT, true);
        for (Subscription subscription : targets) {
            String deadLetterQueue = deadLetterQueue(subscription.name());
            channel.queueDeclare(deadLetterQueue, true, false, false, null);
            channel.queueBind(deadLetterQueue, deadLetterExchange(), subscription.name());
            Map<String, Object> arguments = new HashMap<>();
            arguments.put("x-dead-letter-exchange", deadLetterExchange());
            arguments.put("x-dead-letter-routing-key", subscription.name());
            channel.queueDeclare(subscription.name(), true, false, false, arguments);
            channel.queueBind(subscription.name(), options.exchange(), subscription.topicName());
        }
    }

    private void handleDelivery(Channel channel, Subscription subscription, com.rabbitmq.client.Delivery delivery) {
        long tag = delivery.getEnvelope().getDeliveryTag();
        try {
            IIntegrationEvent event;
            try {
                event = mapper.readValue(delivery.getBody(), subscription.eventType());
                if (event == null || event.id() == null || event.occurredOnUtc() == null) {
                    throw new IllegalArgumentException("Integration events require id and occurredOnUtc.");
                }
            } catch (RuntimeException ex) {
                LOG.error("Subscription {} received an unreadable message; dead-lettered.", subscription.name(), ex);
                channel.basicNack(tag, false, false);
                return;
            }
            String traceParent = traceParentOf(delivery.getProperties());
            boolean ok = dispatcher.deliver(subscription, event, traceParent, transportName());
            // Acks come from several threads, which is safe only one delivery at a time (multiple = false).
            if (ok) {
                channel.basicAck(tag, false);
            } else {
                channel.basicNack(tag, false, false);
            }
        } catch (IOException | RuntimeException ex) {
            LOG.warn("Subscription {} could not settle a delivery; the broker redelivers it: {}",
                    subscription.name(), ex.getMessage());
        }
    }

    private static String traceParentOf(AMQP.BasicProperties properties) {
        Map<String, Object> headers = properties.getHeaders();
        Object raw = headers == null ? null : headers.get("traceparent");
        return raw == null ? null : raw.toString();
    }

    @Override
    public void publish(IIntegrationEvent event) {
        Objects.requireNonNull(event, "event");
        if (stopped.get()) {
            throw new IllegalStateException("The event bus is stopped.");
        }
        if (!started.get()) {
            throw new IllegalStateException("The event bus has not started.");
        }
        awaitConnection();
        String topic = EventBusSubscriptions.buildTopicName(event.getClass());
        dispatcher.recordPublished(topic);
        Map<String, String> attrs = Map.of(
                "messaging.system", transportName(),
                "messaging.destination.name", topic,
                "messaging.message.id", event.id().toString());
        try (TraceContext.SpanScope span = TraceContext.startSpan(
                "publish " + topic, TraceContext.SpanKind.PRODUCER, null, attrs)) {
            Map<String, Object> headers = new HashMap<>();
            headers.put("traceparent", span.context().toTraceParent());
            AMQP.BasicProperties properties = MessageProperties.PERSISTENT_BASIC.builder()
                    .messageId(event.id().toString())
                    .type(topic)
                    .contentType("application/json")
                    .headers(headers)
                    .build();
            byte[] body = mapper.writeValueAsString(event).getBytes(StandardCharsets.UTF_8);
            boolean mandatory = !subscriptions.forTopic(topic).isEmpty();
            Publisher publisher = borrowPublisher();
            try {
                publisher.publish(options.exchange(), topic, mandatory, properties, body);
                idlePublishers.offer(publisher);
            } catch (IOException | TimeoutException | InterruptedException | RuntimeException ex) {
                // Its confirm state is unknown now, so the next publisher must not reuse it.
                publisher.channel.abort();
                throw ex;
            }
        } catch (IOException | TimeoutException ex) {
            throw new IllegalStateException("RabbitMQ did not confirm event " + event.id() + ".", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing " + event.id() + ".", ex);
        }
    }

    private Publisher borrowPublisher() throws IOException {
        Publisher idle = idlePublishers.poll();
        if (idle != null) {
            return idle;
        }
        Connection conn = connection;
        if (conn == null) {
            throw new IOException("RabbitMQ is not connected.");
        }
        return new Publisher(conn.createChannel());
    }

    /** One outstanding publish per channel. A failed publisher is discarded. */
    private static final class Publisher {
        private final Channel channel;
        private volatile String returned;

        Publisher(Channel channel) throws IOException {
            this.channel = channel;
            channel.confirmSelect();
            channel.addReturnListener(message -> returned = message.getReplyText());
        }

        void publish(String exchange, String key, boolean mandatory, AMQP.BasicProperties properties, byte[] body)
                throws IOException, InterruptedException, TimeoutException {
            channel.basicPublish(exchange, key, mandatory, properties, body);
            // RabbitMQ sends basic.return before the confirm, even when that confirm is an ack.
            channel.waitForConfirmsOrDie(CONNECT_WAIT_MS);
            if (returned != null) {
                throw new IOException("RabbitMQ returned the message for " + key + ": " + returned);
            }
        }
    }

    private void awaitConnection() {
        try {
            if (!connected.await(CONNECT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("RabbitMQ is not connected yet.");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for RabbitMQ.", ex);
        }
    }

    @Override
    public int pendingCount(String subscriptionName) {
        return queueDepth(subscriptionName);
    }

    @Override
    public int deadLetterCount(String subscriptionName) {
        return queueDepth(deadLetterQueue(subscriptionName));
    }

    /** The queue's ready messages, or zero while the broker is unreachable. */
    private int queueDepth(String queue) {
        Connection conn = connection;
        if (!isReady(conn)) {
            return 0;
        }
        try (Channel channel = conn.createChannel()) {
            return (int) Math.min(Integer.MAX_VALUE, channel.messageCount(queue));
        } catch (Exception ex) {
            return 0;
        }
    }

    private boolean isReady(Connection conn) {
        return conn != null && conn.isOpen() && connected.getCount() == 0;
    }

    /**
     * Publishes each dead letter to the subscription's own queue (not to its topic, which would reach every
     * subscriber) and acks it once the broker has the copy. If anything fails in between, the message is still in
     * the dead-letter queue; at worst it is delivered twice, which the inbox ignores.
     */
    @Override
    public int redrive(String subscriptionName) {
        Connection conn = connection;
        if (!isReady(conn)) {
            throw new IllegalStateException("RabbitMQ is not connected.");
        }
        int moved = 0;
        try {
            Channel channel = conn.createChannel();
            try {
                Publisher publisher = new Publisher(channel);
                String source = deadLetterQueue(subscriptionName);
                int depth = channel.queueDeclarePassive(source).getMessageCount();
                // Fail before reading the first message if the destination is already missing.
                channel.queueDeclarePassive(subscriptionName);
                // Only what is there now: a message that fails again comes back to this queue.
                while (moved < depth) {
                    GetResponse message = channel.basicGet(source, false);
                    if (message == null) {
                        break;
                    }
                    // The queue can disappear after the passive check. Require a route for every copy.
                    publisher.publish("", subscriptionName, true, copyOf(message.getProps()), message.getBody());
                    channel.basicAck(message.getEnvelope().getDeliveryTag(), false);
                    moved++;
                }
            } finally {
                // Returns a message that was not acked to the dead-letter queue.
                channel.abort();
            }
            return moved;
        } catch (IOException | TimeoutException | RuntimeException ex) {
            throw new IllegalStateException(
                    "RabbitMQ failed after " + moved + " dead letters of " + subscriptionName + " were moved.", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while redriving " + subscriptionName + ".", ex);
        }
    }

    /** The message's own properties and trace, without the broker's {@code x-death} headers. */
    private static AMQP.BasicProperties copyOf(AMQP.BasicProperties original) {
        String traceParent = traceParentOf(original);
        return MessageProperties.PERSISTENT_BASIC.builder()
                .messageId(original.getMessageId())
                .type(original.getType())
                .contentType(original.getContentType())
                .timestamp(original.getTimestamp())
                .headers(traceParent == null ? Map.of() : Map.of("traceparent", traceParent))
                .build();
    }

    /** Cancels the consumers, waits up to 5 s for deliveries in progress, then closes the connection. */
    @Override
    public synchronized void close() {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        if (connector != null) {
            connector.interrupt();
        }
        synchronized (consumers) {
            for (Consumer consumer : consumers) {
                try {
                    consumer.channel().basicCancel(consumer.tag());
                } catch (Exception ignored) {
                    // Closing the connection below cancels it anyway.
                }
            }
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (dispatcher.inFlight() > 0 && System.nanoTime() < deadline) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        closeQuietly();
        consumerExecutor.shutdown();
    }

    private void closeQuietly() {
        Connection conn = connection;
        connection = null;
        idlePublishers.clear();
        synchronized (consumers) {
            consumers.clear();
        }
        if (conn != null) {
            try {
                conn.close(2_000);
            } catch (Exception ignored) {
                // Already closed.
            }
        }
    }
}
