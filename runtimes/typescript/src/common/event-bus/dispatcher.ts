import { setTimeout as delay } from "node:timers/promises";
import { newUuid } from "../domain/index.js";
import { runWithSpan } from "../telemetry.js";
import type { IIntegrationEvent } from "./events.js";
import type { EventBusSubscription } from "./subscriptions.js";
import { logger } from "../logger.js";
import { MetricNames, metrics } from "../metrics.js";

export const IN_MEMORY_TRANSPORT = "in-memory";

/**
 * How many deliveries per consumer must be dead-lettered in a row before a subscription counts as failing. Under
 * load that takes about 4.5 seconds with the default retries, so a short outage is still waited out.
 */
const FAIL_FAST_AFTER = 20;

export interface EventBusOptions {
  readonly channelCapacity: number;
  readonly maxDeliveryAttempts: number;
  readonly initialRetryDelayMs: number;
  /** Deliveries of one subscription handled at the same time (EventBus__ConsumerConcurrency). */
  readonly consumerConcurrency: number;
}

export const DEFAULT_EVENT_BUS_OPTIONS: EventBusOptions = {
  channelCapacity: 1024,
  maxDeliveryAttempts: 3,
  initialRetryDelayMs: 75,
  consumerConcurrency: 4,
};

export interface DeadLetterItem {
  readonly id: string;
  readonly eventId: string;
  readonly topicName: string;
  readonly subscriptionName: string;
  readonly errorMessage: string;
  readonly attempts: number;
  readonly failedAtUtc: string;
}

export interface ReplayOutcome {
  /** False for an unknown dead-letter id. */
  readonly found: boolean;
  /** The handler's error when it used up its attempts again; null once it succeeded. */
  readonly error: string | null;
}

interface StoredDeadLetter {
  readonly item: DeadLetterItem;
  readonly subscription: EventBusSubscription;
  readonly event: IIntegrationEvent;
}

function deadLetterKey(subscription: EventBusSubscription, event: IIntegrationEvent): string {
  return `${subscription.name}:${event.id}`;
}

/**
 * Runs one subscription's handler for one event, for every transport: retries with exponential
 * backoff, consumer spans, delivery counters and the dead-letter list.
 */
export class SubscriptionDispatcher {
  public readonly options: EventBusOptions;
  public inFlight = 0;
  public published = 0;
  private readonly deadLetters = new Map<string, StoredDeadLetter>();

  public constructor(options: Partial<EventBusOptions> = {}) {
    this.options = {
      channelCapacity: options.channelCapacity ?? DEFAULT_EVENT_BUS_OPTIONS.channelCapacity,
      maxDeliveryAttempts: Math.max(1, options.maxDeliveryAttempts ?? DEFAULT_EVENT_BUS_OPTIONS.maxDeliveryAttempts),
      initialRetryDelayMs: Math.max(0, options.initialRetryDelayMs ?? DEFAULT_EVENT_BUS_OPTIONS.initialRetryDelayMs),
      consumerConcurrency: Math.max(1, Math.floor(options.consumerConcurrency ?? DEFAULT_EVENT_BUS_OPTIONS.consumerConcurrency)),
    };
  }

  /** Resolves true once the handler succeeds, or false after the last attempt is dead-lettered. */
  /** Counts a publish for the architecture endpoint and the eventbus.published metric. */
  public recordPublished(topicName: string): void {
    this.published += 1;
    metrics.add(MetricNames.eventBusPublished, 1, { topic: topicName });
  }

  private count(name: string, subscription: { readonly topicName: string; readonly name: string }): void {
    metrics.add(name, 1, { topic: subscription.topicName, subscription: subscription.name });
  }

  public async deliver(
    subscription: EventBusSubscription,
    event: IIntegrationEvent,
    traceParent: string | null,
    transportName: string,
  ): Promise<boolean> {
    this.inFlight += 1;
    try {
      return await this.deliverWithRetry(subscription, event, traceParent, transportName);
    } finally {
      this.inFlight -= 1;
    }
  }

  public deadLetterList(): DeadLetterItem[] {
    return [...this.deadLetters.values()].map((d) => d.item);
  }

  public async replay(deadLetterId: string, transportName: string): Promise<ReplayOutcome> {
    const stored = [...this.deadLetters.values()].find((d) => d.item.id.toLowerCase() === deadLetterId.toLowerCase());
    if (!stored) {
      return { found: false, error: null };
    }
    if (await this.deliver(stored.subscription, stored.event, null, transportName)) {
      return { found: true, error: null };
    }
    // The failed replay replaced the stored item, so it carries the latest error.
    const latest = this.deadLetters.get(deadLetterKey(stored.subscription, stored.event)) ?? stored;
    return { found: true, error: latest.item.errorMessage };
  }

  /**
   * How often a delivery is tried. The in-memory bus keeps the publisher, and so the event's other subscribers,
   * waiting while a delivery is retried. A subscription that fails every event therefore gets one attempt per
   * delivery until one succeeds; the outbox delivers the event again later. With RabbitMQ nobody waits for the
   * handler, so it always gets every attempt.
   */
  private attemptsFor(subscription: EventBusSubscription, transportName: string): number {
    const failing = subscription.failedInARow >= FAIL_FAST_AFTER * this.options.consumerConcurrency;
    return failing && transportName === IN_MEMORY_TRANSPORT ? 1 : this.options.maxDeliveryAttempts;
  }

  private async deliverWithRetry(
    subscription: EventBusSubscription,
    event: IIntegrationEvent,
    traceParent: string | null,
    transportName: string,
  ): Promise<boolean> {
    const key = deadLetterKey(subscription, event);
    const maxAttempts = this.attemptsFor(subscription, transportName);
    for (let attempt = 1; ; attempt += 1) {
      try {
        await runWithSpan(
          `process ${subscription.name}`,
          "CONSUMER",
          {
            "messaging.system": transportName,
            "messaging.destination.name": subscription.topicName,
            "messaging.consumer.group.name": subscription.name,
            "messaging.message.id": event.id,
            "messaging.delivery.attempt": attempt,
          },
          () => subscription.handler.handle(event),
          traceParent,
        );
        this.deadLetters.delete(key);
        subscription.failedInARow = 0;
        subscription.delivered += 1;
        this.count(MetricNames.eventBusDelivered, subscription);
        return true;
      } catch (err) {
        const message = err instanceof Error ? err.message : String(err);
        if (attempt >= maxAttempts) {
          logger.error(`Subscription ${subscription.name} exhausted ${attempt} attempts for event ${event.id}; dead-lettered: ${message}`);
          this.recordDeadLetter(key, subscription, event, attempt, message);
          subscription.failedInARow += 1;
          subscription.deadLettered += 1;
          this.count(MetricNames.eventBusDeadLettered, subscription);
          return false;
        }
        const backoffMs = this.options.initialRetryDelayMs * (1 << (attempt - 1));
        logger.warn(`Subscription ${subscription.name} failed event ${event.id} on attempt ${attempt}/${maxAttempts}; retrying in ${backoffMs}ms: ${message}`);
        subscription.retried += 1;
        this.count(MetricNames.eventBusRetried, subscription);
        await delay(backoffMs);
      }
    }
  }

  private recordDeadLetter(
    key: string,
    subscription: EventBusSubscription,
    event: IIntegrationEvent,
    attempts: number,
    errorMessage: string,
  ): void {
    // A redelivery that fails again keeps the existing id, so it stays stable for replay.
    const id = this.deadLetters.get(key)?.item.id ?? newUuid();
    this.deadLetters.set(key, {
      item: {
        id,
        eventId: event.id,
        topicName: subscription.topicName,
        subscriptionName: subscription.name,
        errorMessage,
        attempts,
        failedAtUtc: new Date().toISOString(),
      },
      subscription,
      event,
    });
  }
}
