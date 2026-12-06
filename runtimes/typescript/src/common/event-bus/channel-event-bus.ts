import { outboxDelivery } from "../application/event-bus.js";
import { setTimeout as delay } from "node:timers/promises";
import {
  type DeadLetterItem,
  type EventBusDiagnosticsSnapshot,
  type IEventBus,
  type IEventBusDiagnostics,
  type IIntegrationEvent,
  type TopicSubscriptionTelemetry,
  runWithSpan,
} from "../application/index.js";
import { newUuid } from "../domain/index.js";
import {
  type IntegrationEventEnvelope,
  type SubscriptionChannel,
  TopicSubscriptionRegistry,
  buildTopicName,
} from "./topic-registry.js";

export interface EventBusOptions {
  readonly channelCapacity: number;
  readonly maxDeliveryAttempts: number;
  readonly initialRetryDelayMs: number;
}

export const DEFAULT_EVENT_BUS_OPTIONS: EventBusOptions = {
  channelCapacity: 1024,
  maxDeliveryAttempts: 3,
  initialRetryDelayMs: 75,
};

interface StoredDeadLetter {
  readonly item: DeadLetterItem;
  readonly targetChannel: SubscriptionChannel;
  readonly envelope: IntegrationEventEnvelope;
}

export class ChannelEventBus implements IEventBus, IEventBusDiagnostics {
  private readonly registry: TopicSubscriptionRegistry;
  private readonly options: EventBusOptions;
  private readonly deadLetters = new Map<string, StoredDeadLetter>();
  private totalPublished = 0;
  private activeInFlight = 0;
  private consumerLoops: Promise<void>[] = [];
  private started = false;
  private stopping = false;

  public constructor(
    registry: TopicSubscriptionRegistry,
    options: Partial<EventBusOptions> = {},
  ) {
    this.registry = registry;
    this.options = {
      channelCapacity: options.channelCapacity ?? DEFAULT_EVENT_BUS_OPTIONS.channelCapacity,
      maxDeliveryAttempts: options.maxDeliveryAttempts ?? DEFAULT_EVENT_BUS_OPTIONS.maxDeliveryAttempts,
      initialRetryDelayMs: options.initialRetryDelayMs ?? DEFAULT_EVENT_BUS_OPTIONS.initialRetryDelayMs,
    };
  }

  public start(): void {
    if (this.started) {
      return;
    }
    this.started = true;
    this.stopping = false;

    const subscriptions = this.registry.ensureFrozen(this.options.channelCapacity);
    this.consumerLoops = subscriptions.map((sub) => this.consumeLoop(sub));
  }

  public async stop(): Promise<void> {
    if (!this.started || this.stopping) {
      return;
    }
    this.stopping = true;
    const subscriptions = this.registry.ensureFrozen(this.options.channelCapacity);
    for (const sub of subscriptions) {
      sub.channel.close();
    }
    await Promise.allSettled(this.consumerLoops);
  }

  public async publish<TEvent extends IIntegrationEvent>(integrationEvent: TEvent): Promise<void> {
    if (!integrationEvent) {
      throw new Error("integrationEvent must not be null or undefined.");
    }

    const topicName = buildTopicName(integrationEvent.eventTypeName);
    this.totalPublished += 1;

    const subscriptions = this.registry.getSubscriptionsForEvent(
      integrationEvent.eventTypeName,
      this.options.channelCapacity,
    );

    if (subscriptions.length === 0) {
      return;
    }

    await runWithSpan(
      `publish ${topicName}`,
      "PRODUCER",
      {
        "messaging.system": "modular_monolith.channels",
        "messaging.destination.name": topicName,
        "messaging.message.id": integrationEvent.id,
        "messaging.destination.subscription.count": subscriptions.length,
      },
      async (ctx) => {
        const envelope: IntegrationEventEnvelope = {
          event: integrationEvent,
          topicName,
          traceParent: ctx.traceParent,
          publishedAtUtc: new Date(),
        };

        await Promise.all(subscriptions.map(async (subscription) => {
          if (!outboxDelivery.getStore()) {
            await subscription.channel.write(envelope);
            return;
          }
          await new Promise<void>((resolve, reject) => {
            const acknowledge = (error?: Error): void => error ? reject(error) : resolve();
            subscription.channel.write({ ...envelope, acknowledge }).catch(reject);
          });
        }));
      },
    );
  }

  public getSnapshot(): EventBusDiagnosticsSnapshot {
    const channels = this.registry.ensureFrozen(this.options.channelCapacity);

    const subscriptions: TopicSubscriptionTelemetry[] = channels
      .map((c) => ({
        topicName: c.topicName,
        eventTypeName: c.eventTypeName,
        subscriptionName: c.subscriptionName,
        handlerTypeName: c.handlerTypeName,
        pendingMessages: c.pendingCount,
        deliveredCount: c.deliveredCount,
        retriedCount: c.retriedCount,
        deadLetteredCount: c.deadLetteredCount,
      }))
      .sort((a, b) => {
        if (a.topicName !== b.topicName) {
          return a.topicName < b.topicName ? -1 : 1;
        }
        if (a.subscriptionName !== b.subscriptionName) {
          return a.subscriptionName < b.subscriptionName ? -1 : 1;
        }
        return 0;
      });

    const deadLetters: DeadLetterItem[] = Array.from(this.deadLetters.values())
      .map((d) => d.item)
      .sort((a, b) => (a.failedAtUtc > b.failedAtUtc ? -1 : a.failedAtUtc < b.failedAtUtc ? 1 : 0));

    let totalDelivered = 0;
    let totalRetried = 0;
    let totalDeadLettered = 0;
    for (const s of subscriptions) {
      totalDelivered += s.deliveredCount;
      totalRetried += s.retriedCount;
      totalDeadLettered += s.deadLetteredCount;
    }

    return {
      totalPublished: this.totalPublished,
      totalDelivered,
      totalRetried,
      totalDeadLettered,
      activeInFlight: this.activeInFlight,
      subscriptions,
      deadLetters,
    };
  }

  public async replayDeadLetter(deadLetterId: string): Promise<boolean> {
    const key = deadLetterId.toLowerCase();
    let foundKey: string | null = null;
    let stored: StoredDeadLetter | undefined;

    for (const [k, v] of this.deadLetters.entries()) {
      if (v.item.id.toLowerCase() === key) {
        foundKey = k;
        stored = v;
        break;
      }
    }

    if (!foundKey || !stored) {
      return false;
    }

    this.deadLetters.delete(foundKey);
    await stored.targetChannel.channel.write(stored.envelope);
    return true;
  }

  public async waitForIdle(timeoutMs: number): Promise<boolean> {
    const channels = this.registry.ensureFrozen(this.options.channelCapacity);
    const deadline = Date.now() + Math.max(10, timeoutMs);

    while (Date.now() < deadline) {
      const anyPending =
        this.activeInFlight > 0 || channels.some((c) => c.pendingCount > 0);

      if (!anyPending) {
        await delay(20);
        if (this.activeInFlight === 0 && channels.every((c) => c.pendingCount === 0)) {
          return true;
        }
      }

      await delay(15);
    }

    return false;
  }

  private async consumeLoop(subscription: SubscriptionChannel): Promise<void> {
    for await (const envelope of subscription.channel) {
      this.activeInFlight += 1;
      try {
        await this.deliverWithRetry(subscription, envelope);
      } finally {
        this.activeInFlight -= 1;
      }
    }
  }

  private async deliverWithRetry(
    subscription: SubscriptionChannel,
    envelope: IntegrationEventEnvelope,
  ): Promise<void> {
    const maxAttempts = Math.max(1, this.options.maxDeliveryAttempts);

    for (let attempt = 1; attempt <= maxAttempts; attempt += 1) {
      try {
        await runWithSpan(
          `process ${subscription.subscriptionName}`,
          "CONSUMER",
          {
            "messaging.system": "modular_monolith.channels",
            "messaging.destination.name": subscription.topicName,
            "messaging.consumer.group.name": subscription.subscriptionName,
            "messaging.message.id": envelope.event.id,
            "messaging.delivery.attempt": attempt,
          },
          async () => {
            const handler = subscription.handlerFactory();
            await handler.handle(envelope.event);
          },
          envelope.traceParent,
        );

        this.deadLetters.delete(subscription.subscriptionName + ":" + envelope.event.id);
        envelope.acknowledge?.();
        subscription.recordDelivered();
        return;
      } catch (err) {
        if (this.stopping) {
          envelope.acknowledge?.(new Error("Channel stopped before delivery committed."));
          return;
        }

        if (attempt < maxAttempts) {
          subscription.recordRetry();
          const backoffMs = this.options.initialRetryDelayMs * (1 << (attempt - 1));
          if (backoffMs > 0) {
            await delay(backoffMs);
          }
        } else {
          this.recordDeadLetter(subscription, envelope, attempt, err);
          envelope.acknowledge?.(err instanceof Error ? err : new Error(String(err)));
        }
      }
    }
  }

  private recordDeadLetter(
    subscription: SubscriptionChannel,
    envelope: IntegrationEventEnvelope,
    attempts: number,
    err: unknown,
  ): void {
    const key = subscription.subscriptionName + ":" + envelope.event.id;
    const existing = this.deadLetters.get(key);
    if (!existing) {
      subscription.recordDeadLetter();
    }
    const id = existing?.item.id ?? newUuid();
    const errorMessage = err instanceof Error ? err.message : String(err);

    const item: DeadLetterItem = {
      id,
      eventId: envelope.event.id,
      topicName: subscription.topicName,
      subscriptionName: subscription.subscriptionName,
      errorMessage,
      attempts,
      failedAtUtc: new Date().toISOString(),
    };

    this.deadLetters.set(key, {
      item,
      targetChannel: subscription,
      envelope,
    });
  }
}
