// The RabbitMQ transport against a real broker. verify.sh and CI start one; without APP_TEST_RABBITMQ_URL
// (or APP_TEST_EVENT_BUS=RabbitMq and a local broker) these tests are skipped.
import assert from "node:assert/strict";
import net from "node:net";
import { describe, it, type TestContext } from "node:test";
import { setTimeout as delay } from "node:timers/promises";
import amqp from "amqplib";
import { newUuid } from "../src/common/domain/index.js";
import { createEventBus, type EventBusConfig, type EventBusRuntime } from "../src/common/event-bus/create-event-bus.js";
import type { IIntegrationEvent } from "../src/common/event-bus/events.js";

const BROKER_URL = process.env["APP_TEST_RABBITMQ_URL"]?.trim() || "amqp://guest:guest@localhost:5672/";
const BROKER_AVAILABLE =
  Boolean(process.env["APP_TEST_RABBITMQ_URL"]?.trim()) || process.env["APP_TEST_EVENT_BUS"]?.trim().toLowerCase() === "rabbitmq";

interface ProbeIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "BrokerProbeIntegrationEvent";
  readonly seq: number;
}
const probe = (seq: number): ProbeIntegrationEvent => ({
  id: newUuid(),
  eventTypeName: "BrokerProbeIntegrationEvent",
  occurredOnUtc: new Date(),
  seq,
});

interface Gate {
  readonly promise: Promise<void>;
  readonly open: () => void;
}
function gate(): Gate {
  let open!: () => void;
  const promise = new Promise<void>((resolve) => {
    open = resolve;
  });
  return { promise, open };
}

/** Fails the test instead of hanging when a latch is never released. */
function within<T>(promise: Promise<T>, what: string, ms = 20_000): Promise<T> {
  let timer!: NodeJS.Timeout;
  const expired = new Promise<never>((_, reject) => {
    timer = setTimeout(() => reject(new Error(`Timed out waiting for ${what}`)), ms);
  });
  return Promise.race([promise, expired]).finally(() => clearTimeout(timer));
}

async function until(condition: () => boolean | Promise<boolean>, what: string): Promise<void> {
  for (const deadline = Date.now() + 10_000; !(await condition()); ) {
    assert.ok(Date.now() < deadline, `Timed out waiting for ${what}`);
    await delay(20);
  }
}

function rabbitBus(exchange: string, options: Partial<EventBusConfig> = {}, connectionString = BROKER_URL): EventBusRuntime {
  return createEventBus({
    transport: "RabbitMq",
    rabbitMq: { connectionString, exchange },
    channelCapacity: 16,
    maxDeliveryAttempts: 1,
    initialRetryDelayMs: 1,
    consumerConcurrency: 1,
    ...options,
  });
}

/** A TCP hop in front of the broker, so a test can take the broker away from the bus and bring it back. */
class BrokerLink {
  private readonly sockets = new Set<net.Socket>();
  private readonly server = net.createServer((client) => {
    const { hostname, port } = new URL(BROKER_URL);
    const upstream = net.connect(Number(port || 5672), hostname);
    for (const [from, to] of [[client, upstream], [upstream, client]] as const) {
      this.sockets.add(from);
      from.on("error", () => undefined);
      from.on("close", () => {
        this.sockets.delete(from);
        to.destroy();
      });
      from.pipe(to);
    }
  });

  private constructor(private readonly port: number) {}

  /** Picks a free port. Nothing listens on it until `up()`. */
  public static async create(t: TestContext): Promise<BrokerLink> {
    const reserved = net.createServer();
    await new Promise<void>((resolve) => reserved.listen(0, "127.0.0.1", resolve));
    const { port } = reserved.address() as net.AddressInfo;
    await new Promise((resolve) => reserved.close(resolve));
    const link = new BrokerLink(port);
    t.after(() => link.down());
    return link;
  }

  public get url(): string {
    const url = new URL(BROKER_URL);
    url.hostname = "127.0.0.1";
    url.port = String(this.port);
    return url.href;
  }

  public up(): Promise<void> {
    return new Promise((resolve) => this.server.listen(this.port, "127.0.0.1", resolve));
  }

  /** Cuts every open connection; new ones are still accepted. */
  public cut(): void {
    for (const socket of this.sockets) {
      socket.destroy();
    }
  }

  private down(): void {
    this.cut();
    this.server.close();
  }
}

/** Deletes what a test declared, over a connection of its own. */
async function dropTopology(exchange: string, ...queues: string[]): Promise<void> {
  const connection = await amqp.connect(BROKER_URL);
  const channel = await connection.createChannel();
  for (const queue of queues) {
    await channel.deleteQueue(queue);
    await channel.deleteQueue(`${queue}.dead-letter`);
  }
  await channel.deleteExchange(exchange);
  await channel.deleteExchange(`${exchange}.dead-letter`);
  await connection.close();
}

describe("RabbitMQ transport (integration)", { skip: !BROKER_AVAILABLE }, () => {
  it("a queue hands ConsumerConcurrency deliveries to the handler at a time", async () => {
    const concurrency = 3;
    const messages = concurrency + 2;
    const runId = newUuid().slice(-12);
    const exchange = `ts-prefetch-${runId}`;
    const subscriptionName = `${exchange}.queue`;
    const { bus, subscriptions, diagnostics } = rabbitBus(exchange, { consumerConcurrency: concurrency });
    const slotsBusy = gate();
    const release = gate();
    const allHandled = gate();
    let inFlight = 0;
    let maxInFlight = 0;
    let handled = 0;
    subscriptions.subscribe<ProbeIntegrationEvent>({
      eventTypeName: "BrokerProbeIntegrationEvent",
      name: subscriptionName,
      handler: {
        handlerTypeName: "PrefetchProbeConsumer",
        async handle() {
          inFlight += 1;
          maxInFlight = Math.max(maxInFlight, inFlight);
          if (inFlight === concurrency) {
            slotsBusy.open();
          }
          await release.promise;
          inFlight -= 1;
          handled += 1;
          if (handled === messages) {
            allHandled.open();
          }
        },
      },
    });

    await bus.start();
    try {
      for (let seq = 0; seq < messages; seq += 1) {
        await bus.publish(probe(seq));
      }
      await within(slotsBusy.promise, `${concurrency} deliveries of one queue in flight together`);
      // The broker holds back the rest: unacked deliveries here plus the messages still ready in the queue.
      assert.equal(inFlight, concurrency);
      assert.equal(await bus.pendingCount(subscriptionName), messages);

      release.open();
      await within(allHandled.promise, "every delivery to be handled");
      assert.equal(maxInFlight, concurrency);
      assert.equal(await diagnostics.waitForIdle(5000), true);
      assert.equal(await bus.pendingCount(subscriptionName), 0, "every delivery was acked on its own");
    } finally {
      release.open();
      await bus.stop();
      await dropTopology(exchange, subscriptionName);
    }
  });

  it("moves a dead letter once, only to the subscription that failed, until its handler succeeds", async () => {
    const prefix = `ts-test-${newUuid().slice(-12)}`;
    const failingQueue = `${prefix}.fails`;
    const { bus, subscriptions, diagnostics } = rabbitBus(prefix, { maxDeliveryAttempts: 2 });
    const delivered: string[] = [];
    const recovered: string[] = [];
    let fixed = false;
    subscriptions.subscribe<ProbeIntegrationEvent>({
      eventTypeName: "BrokerProbeIntegrationEvent",
      name: `${prefix}.ok`,
      handler: { handlerTypeName: "OkHandler", async handle(ev) { delivered.push(ev.id); } },
    });
    subscriptions.subscribe<ProbeIntegrationEvent>({
      eventTypeName: "BrokerProbeIntegrationEvent",
      name: failingQueue,
      handler: {
        handlerTypeName: "FailingHandler",
        async handle(ev) {
          if (!fixed) {
            throw new Error("fails until it is fixed");
          }
          recovered.push(ev.id);
        },
      },
    });
    const deadLetterDepth = (depth: number) =>
      until(async () => (await bus.deadLetterCount(failingQueue)) === depth, `${depth} messages in the dead-letter queue`);

    const connection = await amqp.connect(BROKER_URL);
    const broker = await connection.createChannel();
    /** Reads the dead letter without removing it. */
    const peek = async () => {
      const msg = await broker.get(`${failingQueue}.dead-letter`);
      assert.ok(msg !== false);
      broker.nack(msg);
      const { messageId, type, contentType, timestamp, deliveryMode, headers } = msg.properties;
      return { messageId, type, contentType, timestamp, deliveryMode, traceParent: headers?.["traceparent"], body: msg.content.toString("utf8") };
    };

    bus.start();
    try {
      const event = probe(1);
      await bus.publish(event);
      await until(() => delivered.length === 1, "the healthy subscription");
      await deadLetterDepth(1);
      const row = (await diagnostics.getSnapshot()).subscriptions.find((s) => s.subscriptionName === failingQueue)!;
      assert.equal(row.deadLetterQueueMessages, 1);
      const original = await peek();
      assert.equal(original.messageId, event.id);
      assert.equal(original.deliveryMode, 2);
      assert.match(String(original.traceParent), /^00-/);
      await deadLetterDepth(1);

      // It moves once although the handler fails again, and the copy is the same message.
      assert.equal(await diagnostics.redrive(failingQueue), 1);
      await until(() => subscriptions.byName(failingQueue)!.deadLettered === 2, "the second failure");
      await deadLetterDepth(1);
      assert.deepEqual(await peek(), original);
      await deadLetterDepth(1);

      fixed = true;
      assert.equal(await diagnostics.redrive(failingQueue), 1);
      await until(() => recovered.length === 1, "the redriven message");
      assert.equal(await diagnostics.waitForIdle(10_000), true);
      assert.deepEqual(recovered, [event.id]);
      assert.deepEqual(delivered, [event.id], "other subscriptions get no second copy");
      assert.equal(diagnostics.getDeadLetters().length, 0);
      assert.equal(await diagnostics.redrive(failingQueue), 0);
    } finally {
      await bus.stop();
      await connection.close();
      await dropTopology(prefix, `${prefix}.ok`, failingQueue);
    }
  });

  it("keeps the dead letter if its destination disappears before or after the queue check", async (t) => {
    const name = `ts-redrive-${newUuid().slice(-12)}`;
    const source = `${name}.dead-letter`;
    const { bus } = rabbitBus(name);
    const connection = await amqp.connect(BROKER_URL);
    t.mock.method(amqp, "connect", async () => connection, { times: 1 });
    const broker = await connection.createChannel();
    bus.start();
    try {
      await bus.publish(probe(0));
      await broker.assertQueue(source);
      broker.sendToQueue(source, Buffer.from("original"));
      await assert.rejects(bus.redrive(name), /stopped after 0 messages/);
      assert.equal((await broker.checkQueue(source)).messageCount, 1);

      await broker.assertQueue(name);
      const redrive = await connection.createConfirmChannel();
      t.mock.method(connection, "createConfirmChannel", async () => redrive, { times: 1 });
      const check = redrive.checkQueue.bind(redrive);
      t.mock.method(redrive, "checkQueue", async (queue: string) => {
        const result = await check(queue);
        if (queue === name) await broker.deleteQueue(name);
        return result;
      });
      await assert.rejects(bus.redrive(name), /stopped after 0 messages.*unroutable/);
      const original = await broker.get(source, { noAck: true });
      assert.ok(original && original.fields.redelivered);
      assert.equal(original.content.toString(), "original");
    } finally {
      await bus.stop();
      await dropTopology(name, name);
    }
  });

  it("rejects only the unrouted publishes with an expected subscriber", async () => {
    const name = `ts-routing-${newUuid().slice(-12)}`;
    const { bus, subscriptions } = rabbitBus(name);
    const received = gate();
    subscriptions.subscribe<ProbeIntegrationEvent>({
      eventTypeName: "BrokerProbeIntegrationEvent",
      name,
      handler: { handlerTypeName: "ProbeConsumer", async handle() { received.open(); } },
    });
    const connection = await amqp.connect(BROKER_URL);
    const broker = await connection.createChannel();
    const optional = { ...probe(0), eventTypeName: "OptionalIntegrationEvent" };
    bus.start();
    try {
      await bus.publish(optional);
      await broker.unbindQueue(name, name, "broker-probe");
      const event = probe(1);
      await Promise.all([
        assert.rejects(bus.publish(event), /unroutable/),
        bus.publish(optional),
        assert.rejects(bus.publish(probe(2)), /unroutable/),
      ]);
      await broker.bindQueue(name, name, "broker-probe");
      await bus.publish(event);
      await within(received.promise, "delivery after restoring the binding");
    } finally {
      await bus.stop();
      await connection.close();
      await dropTopology(name, name);
    }
  });

  it("restores a cancelled consumer when the broker deletes its queue", async () => {
    const name = `ts-cancel-${newUuid().slice(-12)}`;
    const { bus, subscriptions } = rabbitBus(name);
    const handled: number[] = [];
    subscriptions.subscribe<ProbeIntegrationEvent>({
      eventTypeName: "BrokerProbeIntegrationEvent",
      name,
      handler: { handlerTypeName: "ProbeConsumer", async handle(ev) { handled.push(ev.seq); } },
    });
    const connection = await amqp.connect(BROKER_URL);
    const broker = await connection.createChannel();
    bus.start();
    try {
      await bus.publish(probe(1));
      await until(() => handled.length === 1, "initial delivery");
      await broker.deleteQueue(name);
      await until(async () => {
        const inspect = await connection.createChannel();
        inspect.on("error", () => undefined);
        try {
          return (await inspect.checkQueue(name)).consumerCount === 1;
        } catch {
          return false;
        } finally {
          await inspect.close().catch(() => undefined);
        }
      }, "recreated queue and consumer");
      await bus.publish(probe(2));
      await until(() => handled.length === 2, "delivery after cancellation");
      assert.deepEqual(handled, [1, 2]);
    } finally {
      await bus.stop();
      await connection.close();
      await dropTopology(name, name);
    }
  });

  it("an unreadable message is dead-lettered as it came and the next one is handled", async () => {
    const name = `ts-unreadable-${newUuid().slice(-12)}`;
    const { bus, subscriptions } = rabbitBus(name);
    const handled: number[] = [];
    subscriptions.subscribe<ProbeIntegrationEvent>({
      eventTypeName: "BrokerProbeIntegrationEvent",
      name,
      handler: { handlerTypeName: "ProbeConsumer", async handle(ev) { handled.push(ev.seq); } },
    });
    const connection = await amqp.connect(BROKER_URL);
    const broker = await connection.createChannel();
    bus.start();
    try {
      await bus.publish(probe(1));
      broker.sendToQueue(name, Buffer.from("{not json"));
      await bus.publish(probe(2));
      await until(() => handled.length === 2, "both readable messages");
      assert.deepEqual(handled, [1, 2]);
      await until(async () => (await bus.deadLetterCount(name)) === 1, "the unreadable message in the dead-letter queue");
      const dead = await broker.get(`${name}.dead-letter`, { noAck: true });
      assert.equal(dead !== false && dead.content.toString("utf8"), "{not json");
    } finally {
      await bus.stop();
      await connection.close();
      await dropTopology(name, name);
    }
  });

  it("a delivery cut off by a lost connection is handled again after the bus reconnects", async (t) => {
    const link = await BrokerLink.create(t);
    await link.up();
    const name = `ts-reconnect-${newUuid().slice(-12)}`;
    const { bus, subscriptions, diagnostics } = rabbitBus(name, {}, link.url);
    const handled: number[] = [];
    const firstStarted = gate();
    const firstMayFinish = gate();
    subscriptions.subscribe<ProbeIntegrationEvent>({
      eventTypeName: "BrokerProbeIntegrationEvent",
      name,
      handler: {
        handlerTypeName: "ProbeConsumer",
        async handle(ev) {
          handled.push(ev.seq);
          if (handled.length === 1) {
            firstStarted.open();
            await firstMayFinish.promise;
          }
        },
      },
    });
    bus.start();
    try {
      await bus.publish(probe(1));
      await within(firstStarted.promise, "the first delivery");
      link.cut();
      await until(() => handled.length === 2, "the redelivery over the new connection");
      // The first attempt can no longer ack over its closed channel. That must not break the bus.
      firstMayFinish.open();
      await bus.publish(probe(2));
      await until(() => handled.length === 3, "a message published after the reconnect");
      assert.deepEqual(handled, [1, 1, 2]);
      assert.equal(await diagnostics.waitForIdle(5000), true);
      assert.deepEqual([await bus.pendingCount(name), await bus.deadLetterCount(name)], [0, 0]);
    } finally {
      firstMayFinish.open();
      await bus.stop();
      await dropTopology(name, name);
    }
  });

  it("a publish waits for a broker that comes up later, and a stopped bus refuses it", async (t) => {
    const link = await BrokerLink.create(t);
    const name = `ts-late-${newUuid().slice(-12)}`;
    const { bus, subscriptions } = rabbitBus(name, {}, link.url);
    const handled: number[] = [];
    subscriptions.subscribe<ProbeIntegrationEvent>({
      eventTypeName: "BrokerProbeIntegrationEvent",
      name,
      handler: { handlerTypeName: "ProbeConsumer", async handle(ev) { handled.push(ev.seq); } },
    });
    bus.start();
    try {
      const published = bus.publish(probe(1));
      assert.deepEqual([await bus.pendingCount(name), await bus.deadLetterCount(name)], [0, 0]);
      await assert.rejects(bus.redrive(name), /not connected/);
      await link.up();
      await within(published, "the publish to go through");
      await until(() => handled.length === 1, "the delivery");
    } finally {
      await bus.stop();
      await dropTopology(name, name);
    }
    // The outbox keeps the message and retries it: publish must fail, never drop it.
    await assert.rejects(bus.publish(probe(2)), /not connected/);
  });

  it("stop lets the delivery in flight finish and ack", async () => {
    const name = `ts-stop-${newUuid().slice(-12)}`;
    const { bus, subscriptions } = rabbitBus(name);
    const started = gate();
    const mayFinish = gate();
    let finished = false;
    subscriptions.subscribe<ProbeIntegrationEvent>({
      eventTypeName: "BrokerProbeIntegrationEvent",
      name,
      handler: {
        handlerTypeName: "ProbeConsumer",
        async handle() {
          started.open();
          await mayFinish.promise;
          finished = true;
        },
      },
    });
    const connection = await amqp.connect(BROKER_URL);
    const broker = await connection.createChannel();
    bus.start();
    try {
      await bus.publish(probe(1));
      await within(started.promise, "the delivery");
      let stopped = false;
      const stopping = bus.stop().then(() => {
        stopped = true;
      });
      await delay(100);
      assert.equal(stopped, false, "stop waits for the handler");
      mayFinish.open();
      await within(stopping, "the bus to stop");
      assert.equal(finished, true);
      assert.equal((await broker.checkQueue(name)).messageCount, 0, "the message was acked, not returned to the queue");
    } finally {
      mayFinish.open();
      await bus.stop();
      await connection.close();
      await dropTopology(name, name);
    }
  });
});
