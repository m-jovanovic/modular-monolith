import { randomUUID } from "node:crypto";
import { setTimeout as delay } from "node:timers/promises";
import amqp, { type Channel, type ChannelModel, type ConfirmChannel, type ConsumeMessage, type Message } from "amqplib";
import { runWithSpan } from "../telemetry.js";
import type { SubscriptionDispatcher } from "./dispatcher.js";
import { buildTopicName, type IEventBus, type IIntegrationEvent, serializeIntegrationEvent } from "./events.js";
import type { EventBusSubscription, EventBusSubscriptions } from "./subscriptions.js";
import { logger } from "../logger.js";

const NOT_CONNECTED = "RabbitMQ is not connected.";

const deadLetterQueueOf = (subscriptionName: string): string => `${subscriptionName}.dead-letter`;

function traceParentOf(msg: Message): string | null {
  const header: unknown = msg.properties.headers?.["traceparent"];
  return typeof header === "string" ? header : Buffer.isBuffer(header) ? header.toString("utf8") : null;
}

export interface RabbitMqOptions {
  readonly connectionString: string;
  readonly exchange: string;
}

/**
 * Publishes to a durable topic exchange (routing key = topic) and consumes one durable queue per
 * subscription. A delivery that exhausts its attempts is nacked into the subscription's dead-letter queue.
 * The prefetch is `consumerConcurrency`: the broker hands a queue that many unacked messages, each one is
 * handled as it arrives and acked on its own once its handler finished.
 */
export class RabbitMqEventBus implements IEventBus {
  public readonly transportName = "rabbitmq";
  private connection: ChannelModel | null = null;
  private publishChannel: ConfirmChannel | null = null;
  private readonly returned = new Set<string>();
  private readonly unacked = new Map<string, number>();
  private consumers: { channel: Channel; consumerTag: string }[] = [];
  private supervisor: Promise<void> | null = null;
  private stopping = false;

  public constructor(
    private readonly options: RabbitMqOptions,
    private readonly subscriptions: EventBusSubscriptions,
    private readonly dispatcher: SubscriptionDispatcher,
  ) {}

  private get deadLetterExchange(): string {
    return `${this.options.exchange}.dead-letter`;
  }

  public start(): void {
    this.supervisor ??= this.supervise();
  }

  /** Stops taking new deliveries, lets in-flight handlers ack (bounded), then closes the connection. */
  public async stop(): Promise<void> {
    this.stopping = true;
    for (const { channel, consumerTag } of this.consumers) {
      await channel.cancel(consumerTag).catch(() => undefined);
    }
    const deadline = Date.now() + 5000;
    while ([...this.unacked.values()].some((n) => n > 0) && Date.now() < deadline) {
      await delay(20);
    }
    // Closing the connection drops an ack the broker has not read yet; closing the channel waits for it.
    for (const { channel } of this.consumers) {
      await channel.close().catch(() => undefined);
    }
    await this.connection?.close().catch(() => undefined);
    await this.supervisor;
  }

  public async publish<TEvent extends IIntegrationEvent>(event: TEvent): Promise<void> {
    const topicName = buildTopicName(event.eventTypeName);
    this.dispatcher.recordPublished(topicName);
    const channel = await this.waitForPublishChannel(10_000);

    await runWithSpan(
      `publish ${topicName}`,
      "PRODUCER",
      {
        "messaging.system": this.transportName,
        "messaging.destination.name": topicName,
        "messaging.message.id": event.id,
      },
      (ctx) =>
        new Promise<void>((resolve, reject) => {
          // Concurrent publishers share this channel. Match a return to this attempt, even on a retry.
          const correlationId = randomUUID();
          channel.publish(
            this.options.exchange,
            topicName,
            Buffer.from(serializeIntegrationEvent(event)),
            {
              messageId: event.id,
              correlationId,
              mandatory: this.subscriptions.forTopic(topicName).length > 0,
              type: topicName,
              contentType: "application/json",
              persistent: true,
              timestamp: Math.floor(Date.now() / 1000),
              headers: { traceparent: ctx.traceParent },
            },
            (err) => {
              if (this.returned.delete(correlationId)) {
                reject(new Error(`Publish to ${topicName} was unroutable.`));
              } else if (err) {
                reject(err instanceof Error ? err : new Error(String(err)));
              } else {
                resolve();
              }
            },
          );
        }),
    );
  }

  /** The subscription queue's ready messages plus the ones this process holds unacked. */
  public async pendingCount(subscriptionName: string): Promise<number> {
    return (this.unacked.get(subscriptionName) ?? 0) + (await this.queueDepth(subscriptionName));
  }

  public deadLetterCount(subscriptionName: string): Promise<number> {
    return this.queueDepth(deadLetterQueueOf(subscriptionName));
  }

  /**
   * Publishes each dead letter to the subscription's own queue (not to its topic, which would reach every
   * subscriber) and acks it once the broker has the copy. If anything fails in between, the message is still
   * in the dead-letter queue; at worst it is delivered twice, which the inbox ignores.
   */
  public async redrive(subscriptionName: string): Promise<number> {
    if (this.connection === null) {
      throw new Error(NOT_CONNECTED);
    }
    const channel = await this.connection.createConfirmChannel();
    // The broker closing the channel also fails the pending call; without a listener the event would be thrown.
    channel.on("error", () => undefined);
    let moved = 0;
    try {
      const source = deadLetterQueueOf(subscriptionName);
      const { messageCount } = await channel.checkQueue(source);
      await channel.checkQueue(subscriptionName);
      // RabbitMQ returns an unroutable mandatory copy before confirming it. This channel sends one at a time.
      let returned = false;
      channel.on("return", () => { returned = true; });
      // Only what is there now: a message that fails again comes back to this queue.
      while (moved < messageCount) {
        const msg = await channel.get(source, { noAck: false });
        if (msg === false) {
          break;
        }
        await this.publishCopy(channel, subscriptionName, msg);
        if (returned) {
          throw new Error(`Copy to ${subscriptionName} was unroutable.`);
        }
        channel.ack(msg);
        moved += 1;
      }
      return moved;
    } catch (err) {
      const reason = err instanceof Error ? err.message : String(err);
      throw new Error(`The redrive stopped after ${moved} messages: ${reason}`, { cause: err });
    } finally {
      // Closing the channel returns a message that was not acked to the dead-letter queue.
      await channel.close().catch(() => undefined);
    }
  }

  /** Sends the message to one queue through the default exchange and resolves once the broker confirms it. */
  private publishCopy(channel: ConfirmChannel, queue: string, msg: Message): Promise<void> {
    const { messageId, type, contentType, timestamp } = msg.properties;
    const traceParent = traceParentOf(msg);
    return new Promise<void>((resolve, reject) => {
      channel.publish(
        "",
        queue,
        msg.content,
        {
          messageId,
          type,
          contentType,
          timestamp,
          persistent: true,
          mandatory: true,
          headers: traceParent === null ? {} : { traceparent: traceParent },
        },
        (err) => (err ? reject(err instanceof Error ? err : new Error(String(err))) : resolve()),
      );
    });
  }

  /** The queue's ready messages, or zero while the broker is unreachable. */
  private async queueDepth(queue: string): Promise<number> {
    if (this.connection === null || this.publishChannel === null) {
      return 0;
    }
    try {
      const inspect = await this.connection.createChannel();
      inspect.on("error", () => undefined);
      try {
        return (await inspect.checkQueue(queue)).messageCount;
      } finally {
        await inspect.close().catch(() => undefined);
      }
    } catch {
      return 0;
    }
  }

  private async supervise(): Promise<void> {
    while (!this.stopping) {
      let connection: ChannelModel | null = null;
      try {
        const connected = await amqp.connect(this.options.connectionString, { clientProperties: { connection_name: "modular-monolith" } });
        connection = connected;
        connection.on("error", () => undefined);
        const closed = new Promise<void>((resolve) => {
          connected.once("close", () => resolve());
        });
        const publishChannel = await connection.createConfirmChannel();
        publishChannel.on("return", (msg) => this.returned.add(msg.properties.correlationId));
        publishChannel.on("error", () => void connected.close().catch(() => undefined));
        // Publish only after every subscription queue exists, so no event is routed to nowhere.
        await this.declareTopology(publishChannel);
        for (const sub of this.subscriptions.all()) {
          await this.consume(connection, sub);
        }
        this.connection = connection;
        this.publishChannel = publishChannel;
        logger.info(`RabbitMQ event bus consuming ${this.subscriptions.all().length} subscriptions on exchange ${this.options.exchange}.`);
        // stop() found no connection to close when it ran while this was still connecting.
        if (this.stopping) {
          await connection.close().catch(() => undefined);
        }
        await closed;
        if (!this.stopping) {
          logger.warn("RabbitMQ connection closed; reconnecting.");
        }
      } catch (err) {
        // Setup can fail after some consumers have started. Close them before retrying.
        await connection?.close().catch(() => undefined);
        if (this.stopping) return;
        logger.warn(`RabbitMQ is unreachable; retrying in 2s: ${err instanceof Error ? err.message : String(err)}`);
        await delay(2000);
      } finally {
        this.connection = null;
        this.publishChannel = null;
        this.consumers = [];
      }
    }
  }

  private async declareTopology(channel: ConfirmChannel): Promise<void> {
    await channel.assertExchange(this.options.exchange, "topic", { durable: true });
    await channel.assertExchange(this.deadLetterExchange, "direct", { durable: true });
    for (const sub of this.subscriptions.all()) {
      const deadLetterQueue = deadLetterQueueOf(sub.name);
      await channel.assertQueue(deadLetterQueue, { durable: true });
      await channel.bindQueue(deadLetterQueue, this.deadLetterExchange, sub.name);
      await channel.assertQueue(sub.name, {
        durable: true,
        arguments: { "x-dead-letter-exchange": this.deadLetterExchange, "x-dead-letter-routing-key": sub.name },
      });
      await channel.bindQueue(sub.name, this.options.exchange, sub.topicName);
    }
  }

  private async consume(connection: ChannelModel, sub: EventBusSubscription): Promise<void> {
    const channel = await connection.createChannel();
    channel.on("error", () => void connection.close().catch(() => undefined));
    await channel.prefetch(this.dispatcher.options.consumerConcurrency);
    const { consumerTag } = await channel.consume(sub.name, (msg: ConsumeMessage | null) => {
      if (msg === null) {
        // Server-side cancellation leaves the connection open. Let the supervisor rebuild the topology.
        if (!this.stopping) {
          if (this.connection === connection) this.publishChannel = null;
          void connection.close().catch(() => undefined);
        }
        return;
      }
      void this.handle(sub, msg).then((delivered) => {
        try {
          if (delivered) {
            channel.ack(msg);
          } else {
            channel.nack(msg, false, false);
          }
        } catch (err) {
          // The channel closed mid-delivery: the broker redelivers the message, and the inbox skips duplicates.
          logger.warn(`Subscription ${sub.name} could not settle message ${msg.properties.messageId ?? "?"}: ${String(err)}`);
        }
      });
    });
    this.consumers.push({ channel, consumerTag });
  }

  private async handle(sub: EventBusSubscription, msg: ConsumeMessage): Promise<boolean> {
    this.unacked.set(sub.name, (this.unacked.get(sub.name) ?? 0) + 1);
    try {
      let event: IIntegrationEvent;
      try {
        event = sub.decode(msg.content.toString("utf8"));
      } catch {
        logger.error(`Subscription ${sub.name} received an unreadable message and dead-lettered it.`);
        return false;
      }
      return await this.dispatcher.deliver(sub, event, traceParentOf(msg), this.transportName);
    } finally {
      this.unacked.set(sub.name, (this.unacked.get(sub.name) ?? 1) - 1);
    }
  }

  private async waitForPublishChannel(timeoutMs: number): Promise<ConfirmChannel> {
    const deadline = Date.now() + timeoutMs;
    while (this.publishChannel === null) {
      if (Date.now() > deadline || this.stopping) {
        throw new Error(NOT_CONNECTED);
      }
      await delay(100);
    }
    return this.publishChannel;
  }
}
