package io.modularmonolith.common.eventbus

import com.rabbitmq.client.AMQP
import com.rabbitmq.client.BuiltinExchangeType
import com.rabbitmq.client.Channel
import com.rabbitmq.client.Connection
import com.rabbitmq.client.ConnectionFactory
import com.rabbitmq.client.DeliverCallback
import com.rabbitmq.client.Delivery
import com.rabbitmq.client.MessageProperties
import io.modularmonolith.common.RabbitMqSettings
import io.modularmonolith.common.json.AppJson
import io.modularmonolith.common.rethrowIfCancelled
import io.modularmonolith.common.telemetry.SpanKind
import io.modularmonolith.common.telemetry.withSpan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.time.Duration.Companion.seconds

/**
 * RabbitMQ transport, with the same topology in every runtime:
 * - one durable topic exchange (`EventBus__RabbitMq__Exchange`) whose routing key is the topic;
 * - one durable queue per subscription, named after it and bound to its topic;
 * - a delivery that still fails after the in-process retries is rejected into `{subscription}.dead-letter`, through
 *   the direct exchange `{exchange}.dead-letter`.
 *
 * Messages are camelCase JSON with `message_id`, `type` (the topic) and a W3C `traceparent` header.
 *
 * Every queue is consumed with prefetch [consumerConcurrency] and each delivery runs in its own coroutine, so up to
 * that many run at once. The client blocks, so its calls run on [io]. An AMQP channel must not be shared by concurrent
 * publishers: each borrows a confirm channel of its own and returns it.
 */
class RabbitMqEventBus(
    private val settings: RabbitMqSettings,
    private val consumerConcurrency: Int,
    private val subscriptions: Subscriptions,
    private val dispatcher: SubscriptionDispatcher,
) : EventBus {
    private class Consumer(val channel: Channel, val tag: String)

    private val io = Dispatchers.IO.limitedParallelism(IO_PARALLELISM, "rabbitmq")
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.Default)
    private val deliveries = CoroutineScope(SupervisorJob(job) + Dispatchers.Default)
    private val recoveries = CoroutineScope(SupervisorJob(job) + io)
    private val connected = CompletableDeferred<Connection>(job)
    private val idlePublishers = ConcurrentLinkedQueue<Publisher>()
    private val consumers = ConcurrentHashMap<Subscription, Consumer>()
    private val deadLetterExchange = "${settings.exchange}.dead-letter"
    private var connector: Job? = null

    override val transportName = "rabbitmq"

    /** Connects in the background, retrying until the broker answers. */
    override fun start() {
        check(connector == null) { "The event bus has already started." }
        subscriptions.freeze()
        connector = scope.launch(io) {
            while (true) {
                try {
                    connected.complete(connect())
                    log.info("RabbitMQ event bus connected with {} subscriptions.", subscriptions.all.size)
                    return@launch
                } catch (e: Exception) {
                    e.rethrowIfCancelled()
                    log.warn("RabbitMQ is unreachable; retrying in {}: {}", RECONNECT_DELAY, e.message)
                    delay(RECONNECT_DELAY)
                }
            }
        }
    }

    private fun connect(): Connection {
        val factory = ConnectionFactory().apply {
            setUri(settings.connectionString)
            // "amqp://host:5672/" names the empty vhost; the other runtimes treat it as the default "/".
            if (virtualHost.isNullOrEmpty()) virtualHost = "/"
            isAutomaticRecoveryEnabled = true
            isTopologyRecoveryEnabled = true
            networkRecoveryInterval = RECONNECT_DELAY.inWholeMilliseconds
        }
        val connection = factory.newConnection("modular-monolith")
        try {
            val publish = connection.createChannel()
            declareTopology(publish, subscriptions.all)
            idlePublishers += Publisher(publish)
            subscriptions.all.forEach { consume(connection, it) }
            return connection
        } catch (e: Exception) {
            idlePublishers.clear()
            consumers.clear()
            connection.abort()
            throw e
        }
    }

    private fun declareTopology(channel: Channel, targets: List<Subscription>) {
        channel.exchangeDeclare(settings.exchange, BuiltinExchangeType.TOPIC, true)
        channel.exchangeDeclare(deadLetterExchange, BuiltinExchangeType.DIRECT, true)
        for (subscription in targets) {
            val deadLetters = deadLetterQueue(subscription.name)
            channel.queueDeclare(deadLetters, true, false, false, null)
            channel.queueBind(deadLetters, deadLetterExchange, subscription.name)
            val arguments = mapOf(
                "x-dead-letter-exchange" to deadLetterExchange,
                "x-dead-letter-routing-key" to subscription.name,
            )
            channel.queueDeclare(subscription.name, true, false, false, arguments)
            channel.queueBind(subscription.name, settings.exchange, subscription.topic)
        }
    }

    private fun consume(connection: Connection, subscription: Subscription, recovering: Boolean = false) {
        val channel = connection.createChannel()
        try {
            if (recovering) declareTopology(channel, listOf(subscription))
            channel.basicQos(consumerConcurrency)
            val onDelivery = DeliverCallback { _, delivery ->
                deliveries.launch { handleDelivery(channel, subscription, delivery) }
            }
            val tag = channel.basicConsume(subscription.name, false, onDelivery) { _ ->
                recoveries.launch { recoverConsumer(connection, channel, subscription) }
            }
            consumers[subscription] = Consumer(channel, tag)
        } catch (e: Exception) {
            quietly { channel.abort() }
            throw e
        }
    }

    // A server-side basic.cancel leaves the connection open. Automatic network recovery won't run.
    private suspend fun recoverConsumer(connection: Connection, channel: Channel, subscription: Subscription) {
        if (connected.await() !== connection) return
        log.warn("RabbitMQ cancelled the consumer of {}. Retrying in {}.", subscription.name, RECONNECT_DELAY)
        quietly { channel.abort() } // Forget the old consumer before the client can replay it on reconnect.
        while (true) {
            delay(RECONNECT_DELAY)
            try {
                consume(connection, subscription, recovering = true)
                return
            } catch (e: Exception) {
                e.rethrowIfCancelled()
                log.warn("Could not restore consumer of {}: {}", subscription.name, e.message)
            }
        }
    }

    private suspend fun handleDelivery(channel: Channel, subscription: Subscription, delivery: Delivery) {
        val succeeded = try {
            val event = AppJson.decodeFromString(subscription.serializer, delivery.body.decodeToString())
            dispatcher.deliver(subscription, event, delivery.properties.traceParent(), transportName)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // A handler Error must not hold this delivery's prefetch slot forever.
            log.error("Subscription {} failed to process a delivery; dead-lettered.", subscription.name, e)
            false
        }
        try {
            withContext(io) {
                // One tag at a time: other deliveries of this channel are still running.
                val tag = delivery.envelope.deliveryTag
                if (succeeded) channel.basicAck(tag, false) else channel.basicNack(tag, false, false)
            }
        } catch (e: Exception) {
            e.rethrowIfCancelled()
            log.warn("Subscription {} could not settle a delivery; the broker redelivers it: {}",
                subscription.name, e.message)
        }
    }

    override suspend fun publish(event: IntegrationEvent) {
        check(connector != null) { "The event bus has not started." }
        check(job.isActive) { "The event bus is stopped." }
        val connection = checkNotNull(withTimeoutOrNull(CONNECT_WAIT) { connected.await() }) {
            "RabbitMQ is not connected yet."
        }
        val topic = event.topic
        dispatcher.recordPublished(topic)
        val attributes = mapOf(
            "messaging.system" to transportName,
            "messaging.destination.name" to topic,
            "messaging.message.id" to event.id.toString(),
        )
        withSpan("publish $topic", SpanKind.PRODUCER, attributes = attributes) { span ->
            val properties = MessageProperties.PERSISTENT_BASIC.builder()
                .messageId(event.id.toString())
                .type(topic)
                .contentType("application/json")
                .headers(mapOf<String, Any>(TRACE_PARENT to span.context.traceParent))
                .build()
            withContext(io) { publishConfirmed(connection, topic, properties, event.toJson().encodeToByteArray()) }
        }
    }

    private fun publishConfirmed(
        connection: Connection, topic: String, properties: AMQP.BasicProperties, body: ByteArray,
    ) {
        val publisher = idlePublishers.poll() ?: Publisher(connection.createChannel())
        try {
            publisher.publish(settings.exchange, topic, subscriptions.forTopic(topic).isNotEmpty(), properties, body)
        } catch (e: Exception) {
            // Its confirm state is unknown now, so the next publisher must not reuse it.
            quietly { publisher.channel.abort() }
            throw IllegalStateException("RabbitMQ did not confirm event ${properties.messageId}.", e)
        }
        idlePublishers += publisher
    }

    /** One outstanding publish per channel. A failed publisher is discarded. */
    private class Publisher(val channel: Channel) {
        @Volatile
        private var returned: String? = null

        init {
            channel.confirmSelect()
            channel.addReturnListener { message -> returned = message.replyText }
        }

        fun publish(exchange: String, key: String, mandatory: Boolean, properties: AMQP.BasicProperties, body: ByteArray) {
            channel.basicPublish(exchange, key, mandatory, properties, body)
            // RabbitMQ sends basic.return before the confirm, even when that confirm is an ack.
            channel.waitForConfirmsOrDie(CONNECT_WAIT.inWholeMilliseconds)
            check(returned == null) { "RabbitMQ returned the message for $key: $returned" }
        }
    }

    override suspend fun pendingCount(subscription: String): Int = queueDepth(subscription)

    override suspend fun deadLetterCount(subscription: String): Int = queueDepth(deadLetterQueue(subscription))

    /** The queue's ready messages, or zero while the broker is unreachable. */
    private suspend fun queueDepth(queue: String): Int = withContext(io) {
        val channel = runCatching { openConnection()?.createChannel() }.getOrNull() ?: return@withContext 0
        try {
            channel.messageCount(queue).toInt()
        } catch (_: Exception) {
            0
        } finally {
            quietly { channel.abort() }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun openConnection(): Connection? =
        if (connected.isCompleted && !connected.isCancelled) connected.getCompleted().takeIf { it.isOpen } else null

    /**
     * Publishes each dead letter to the subscription's own queue (its topic would reach every subscriber) and acks it
     * once the broker has the copy. If anything fails in between, the message is still in the dead-letter queue; at
     * worst it is delivered twice, which the inbox ignores.
     */
    override suspend fun redrive(subscription: String): Int = withContext(io) {
        val connection = openConnection() ?: throw BrokerUnavailableException("RabbitMQ is not connected.")
        var moved = 0
        try {
            val channel = connection.createChannel()
            try {
                val publisher = Publisher(channel)
                val source = deadLetterQueue(subscription)
                // Only what is there now: a message that fails again comes back to this queue.
                val depth = channel.queueDeclarePassive(source).messageCount
                // Fail early, then require a route for every copy in case the queue disappears later.
                channel.queueDeclarePassive(subscription)
                while (moved < depth) {
                    val message = channel.basicGet(source, false) ?: break
                    publisher.publish("", subscription, true, message.props.withoutBrokerHeaders(), message.body)
                    channel.basicAck(message.envelope.deliveryTag, false)
                    moved++
                }
            } finally {
                // Returns a message that was not acked to the dead-letter queue.
                channel.abort()
            }
            moved
        } catch (e: Exception) {
            throw BrokerUnavailableException("RabbitMQ failed after $moved dead letters of $subscription were moved.", e)
        }
    }

    /** Stops consuming, waits a few seconds for deliveries in progress, then closes the connection. */
    override suspend fun stop() {
        connector?.cancelAndJoin()
        recoveries.coroutineContext.job.cancelAndJoin()
        withContext(io) { consumers.values.forEach { quietly { it.channel.basicCancel(it.tag) } } }
        withTimeoutOrNull(DRAIN_WAIT) { deliveries.coroutineContext.job.children.toList().joinAll() }
        val connection = openConnection()
        job.cancelAndJoin()
        withContext(io) { quietly { connection?.close(CLOSE_TIMEOUT_MS) } }
    }

    /** For cleanup calls: a channel or connection that is already closed is fine. */
    private inline fun quietly(cleanup: () -> Unit) = try {
        cleanup()
    } catch (e: Exception) {
        log.debug("RabbitMQ cleanup failed: {}", e.message)
    }

    private fun deadLetterQueue(subscription: String) = "$subscription.dead-letter"

    private fun AMQP.BasicProperties.traceParent(): String? = headers?.get(TRACE_PARENT)?.toString()

    /** The message's own properties and trace, without the `x-death` headers the broker added. */
    private fun AMQP.BasicProperties.withoutBrokerHeaders(): AMQP.BasicProperties =
        MessageProperties.PERSISTENT_BASIC.builder()
            .messageId(messageId)
            .type(type)
            .contentType(contentType)
            .timestamp(timestamp)
            .headers(traceParent()?.let { mapOf<String, Any>(TRACE_PARENT to it) }.orEmpty())
            .build()

    private companion object {
        const val TRACE_PARENT = "traceparent"
        const val IO_PARALLELISM = 64
        const val CLOSE_TIMEOUT_MS = 2_000
        val CONNECT_WAIT = 10.seconds
        val RECONNECT_DELAY = 2.seconds
        val DRAIN_WAIT = 5.seconds
        val log = LoggerFactory.getLogger(RabbitMqEventBus::class.java)
    }
}
