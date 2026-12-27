package io.modularmonolith.integration

import com.rabbitmq.client.AMQP
import com.rabbitmq.client.ConnectionFactory
import io.modularmonolith.common.EventBusSettings
import io.modularmonolith.common.RabbitMqSettings
import io.modularmonolith.common.domain.newId
import io.modularmonolith.common.eventbus.BrokerUnavailableException
import io.modularmonolith.common.eventbus.RabbitMqEventBus
import io.modularmonolith.common.eventbus.Subscription
import io.modularmonolith.common.eventbus.SubscriptionDispatcher
import io.modularmonolith.common.eventbus.Subscriptions
import io.modularmonolith.common.eventbus.IntegrationEvent
import io.modularmonolith.unit.KernelPingedIntegrationEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** The RabbitMQ transport when the broker, or the way to it, misbehaves. */
@EnabledIfEnvironmentVariable(named = "APP_TEST_RABBITMQ_URL", matches = ".+")
class KernelRabbitMqTests {
    private val url = System.getenv("APP_TEST_RABBITMQ_URL")

    /** Forwards to the broker until [isCut]; cutting closes every connection and refuses new ones. */
    private class Proxy(private val target: URI, private val beforeFirstBody: (() -> Unit)? = null) : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val sockets = ConcurrentLinkedQueue<Socket>()

        @Volatile
        var isCut = false
            set(value) {
                field = value
                if (value) sockets.forEach { it.close() }
            }

        val url = "amqp://guest:guest@127.0.0.1:${server.localPort}/"

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val client = try {
                        server.accept()
                    } catch (_: IOException) {
                        break
                    }
                    if (isCut) {
                        client.close()
                        continue
                    }
                    val broker = Socket(target.host, target.port)
                    sockets += client
                    sockets += broker
                    pipe(client, broker)
                    pipe(broker, client, beforeFirstBody)
                }
            }
        }

        private fun pipe(from: Socket, to: Socket, intercept: (() -> Unit)? = null) = thread(isDaemon = true) {
            try {
                val input = DataInputStream(from.getInputStream())
                val output = to.getOutputStream()
                if (intercept != null) {
                    // AMQP frames carry type, channel and size, then the payload and a one-byte end marker.
                    val header = ByteArray(7)
                    do {
                        input.readFully(header)
                        val body = header[0].toInt() == AMQP.FRAME_BODY
                        if (body) intercept()
                        output.write(header)
                        val size = ByteBuffer.wrap(header, 3, 4).int
                        output.write(input.readNBytes(size + 1))
                    } while (!body)
                }
                input.transferTo(output)
            } catch (_: IOException) {
                // Cut.
            } finally {
                from.close()
                to.close()
            }
        }

        override fun close() {
            server.close()
            sockets.forEach { it.close() }
        }
    }

    private val name = "kernel-${newId()}"
    private val subscriptions = Subscriptions()
    private val dispatcher = SubscriptionDispatcher(EventBusSettings(initialRetryDelay = 1.milliseconds))
    private val received = ConcurrentLinkedQueue<Uuid>()

    init {
        subscriptions.add(
            Subscription(name, "kernel-pinged", "KernelPingedIntegrationEvent", "H", KernelPingedIntegrationEvent.serializer()) {
                event: IntegrationEvent -> received += event.id
            },
        )
    }

    private fun <T> onBroker(block: (com.rabbitmq.client.Channel) -> T): T =
        ConnectionFactory().apply { setUri(url); virtualHost = "/" }.newConnection().use { connection ->
            block(connection.createChannel())
        }

    @AfterTest
    fun delete() = onBroker {
        it.queueDelete(name)
        it.queueDelete("$name.dead-letter")
        it.exchangeDelete(name)
        it.exchangeDelete("$name.dead-letter")
        Unit
    }

    private fun bus(connection: String) = RabbitMqEventBus(RabbitMqSettings(connection, name), 2, subscriptions, dispatcher)

    private suspend fun until(condition: suspend () -> Boolean) =
        withTimeout(20.seconds) { while (!condition()) delay(50.milliseconds) }

    private suspend fun publishUntilAccepted(bus: RabbitMqEventBus): Uuid {
        val event = KernelPingedIntegrationEvent()
        until { runCatching { bus.publish(event) }.isSuccess }
        return event.id
    }

    @Test
    fun `survives a lost broker connection`() = runBlocking {
        Proxy(URI(url)).use { proxy ->
            val bus = bus(proxy.url)
            bus.start()
            val before = publishUntilAccepted(bus)
            until { before in received }

            proxy.isCut = true
            assertFailsWith<Exception> { bus.publish(KernelPingedIntegrationEvent()) }
            assertEquals(0, bus.pendingCount(name))
            assertFailsWith<BrokerUnavailableException> { bus.redrive(name) }

            proxy.isCut = false
            val after = publishUntilAccepted(bus)
            until { after in received }
            bus.stop()
        }
    }

    @Test
    fun `a canceled consumer resubscribes once without losing the connection`() = runBlocking {
        val bus = bus(url)
        bus.start()
        try {
            val before = publishUntilAccepted(bus)
            until { before in received }
            onBroker { it.queueDelete(name) }
            val after = publishUntilAccepted(bus)
            until { after in received }
            assertEquals(listOf(before, after), received.toList())
            assertEquals(1L, onBroker { it.consumerCount(name) })
        } finally {
            bus.stop()
        }
        assertEquals(0L, onBroker { it.consumerCount(name) })
    }

    @Test
    fun `a handler assertion releases the only delivery slot`() = runBlocking {
        val poison = KernelPingedIntegrationEvent()
        val next = KernelPingedIntegrationEvent()
        val handlers = Subscriptions()
        handlers.add(
            Subscription(name, "kernel-pinged", "KernelPingedIntegrationEvent", "H", KernelPingedIntegrationEvent.serializer()) {
                if (it.id == poison.id) throw AssertionError("handler invariant failed")
                received += it.id
            },
        )
        val bus = RabbitMqEventBus(RabbitMqSettings(url, name), 1, handlers, dispatcher)
        bus.start()
        try {
            bus.publish(poison)
            bus.publish(next)
            until { next.id in received }
            until { bus.deadLetterCount(name) == 1 }
            assertEquals(poison.id.toString(), onBroker { it.basicGet("$name.dead-letter", true).props.messageId })
        } finally {
            bus.stop()
        }
    }

    @Test
    fun `dead-letters an unreadable message`() = runBlocking {
        val bus = bus(url)
        bus.start()
        publishUntilAccepted(bus)
        onBroker { it.basicPublish("", name, null, "not json".toByteArray()) }
        until { bus.deadLetterCount(name) == 1 }
        bus.stop()
    }

    @Test
    fun `keeps trying while the topology cannot be declared`() = runBlocking {
        // A queue of the same name with other properties makes the declaration fail.
        onBroker { it.queueDeclare(name, true, false, false, null) }
        val bus = bus(url)
        bus.start()
        delay(500.milliseconds)
        onBroker { it.queueDelete(name) }
        val event = publishUntilAccepted(bus)
        until { event in received }
        bus.stop()
    }

    @Test
    fun `redrive keeps the original if the destination disappears after the passive check`() = runBlocking {
        Proxy(URI(url)) { onBroker { it.queueDelete(name) } }.use { proxy ->
            // Manage the destination ourselves so no consumer can recreate it during the test.
            val bus = RabbitMqEventBus(RabbitMqSettings(proxy.url, name), 1, Subscriptions(), dispatcher)
            bus.start()
            try {
                bus.publish(KernelPingedIntegrationEvent())
                val body = newId().toString()
                onBroker {
                    it.queueDeclare(name, true, false, false, null)
                    it.queueDeclare("$name.dead-letter", true, false, false, null)
                    it.basicPublish("", "$name.dead-letter", null, body.toByteArray())
                }
                until { bus.deadLetterCount(name) == 1 }

                // The proxy drops the destination while forwarding the basic.get reply.
                val failure = assertFailsWith<BrokerUnavailableException> { bus.redrive(name) }
                val rootCause = generateSequence<Throwable>(failure) { it.cause }.last()
                assertContains(rootCause.message.orEmpty(), "NO_ROUTE")
                until { bus.deadLetterCount(name) == 1 }
                onBroker { it.queueDeclare(name, true, false, false, null) }
                assertEquals(1, bus.redrive(name))
                assertEquals(body, onBroker { it.basicGet(name, true).body.decodeToString() })
                assertEquals(0, bus.deadLetterCount(name))
            } finally {
                bus.stop()
            }
        }
    }

    @Test
    fun `refuses to redrive into a queue that is gone`() = runBlocking {
        val bus = bus(url)
        bus.start()
        publishUntilAccepted(bus)
        until { received.isNotEmpty() }
        onBroker { it.queueDelete(name) }
        val failure = assertFailsWith<BrokerUnavailableException> { bus.redrive(name) }
        assertContains(failure.message.orEmpty(), "after 0 dead letters")
        assertEquals(0, bus.pendingCount(name))
        bus.stop()
    }
}
