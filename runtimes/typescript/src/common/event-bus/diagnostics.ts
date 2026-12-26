import { setTimeout as delay } from "node:timers/promises";
import type { DeadLetterItem, ReplayOutcome, SubscriptionDispatcher } from "./dispatcher.js";
import type { IEventBus } from "./events.js";
import type { EventBusSubscriptions } from "./subscriptions.js";

export interface TopicSubscriptionTelemetry {
  readonly topicName: string;
  readonly eventTypeName: string;
  readonly subscriptionName: string;
  readonly handlerTypeName: string;
  readonly pendingMessages: number;
  readonly deliveredCount: number;
  readonly retriedCount: number;
  readonly deadLetteredCount: number;
  /** Depth of the broker dead-letter queue; zero in memory. */
  readonly deadLetterQueueMessages: number;
}

interface QueueDepths {
  readonly pending: number;
  readonly deadLetters: number;
}

/**
 * How long a snapshot waits for the broker. The web console reads the snapshot before it shows anything, so a
 * broker that hangs must not hold it up.
 */
const QUEUE_DEPTH_TIMEOUT_MS = 2000;

/** The anonymous-safe view: counters and subscriptions, no error text. */
export interface EventBusSnapshot {
  readonly transport: string;
  readonly totalPublished: number;
  readonly totalDelivered: number;
  readonly totalRetried: number;
  readonly totalDeadLettered: number;
  readonly activeInFlight: number;
  readonly subscriptions: readonly TopicSubscriptionTelemetry[];
}

/** Reads the dispatcher and the selected transport for the system endpoints and tests. */
export class EventBusDiagnostics {
  private depthRead: Promise<ReadonlyMap<string, QueueDepths>> | null = null;

  public constructor(
    private readonly bus: IEventBus,
    private readonly subscriptions: EventBusSubscriptions,
    private readonly dispatcher: SubscriptionDispatcher,
  ) {}

  public get transportName(): string {
    return this.bus.transportName;
  }

  public async getSnapshot(): Promise<EventBusSnapshot> {
    const depths = await this.queueDepths();
    const rows = this.subscriptions.all().map((sub): TopicSubscriptionTelemetry => ({
      topicName: sub.topicName,
      eventTypeName: sub.eventTypeName,
      subscriptionName: sub.name,
      handlerTypeName: sub.handler.handlerTypeName,
      pendingMessages: depths?.get(sub.name)?.pending ?? 0,
      deliveredCount: sub.delivered,
      retriedCount: sub.retried,
      deadLetteredCount: sub.deadLettered,
      deadLetterQueueMessages: depths?.get(sub.name)?.deadLetters ?? 0,
    }));
    const sum = (pick: (r: TopicSubscriptionTelemetry) => number): number => rows.reduce((acc, r) => acc + pick(r), 0);
    return {
      transport: this.bus.transportName,
      totalPublished: this.dispatcher.published,
      totalDelivered: sum((r) => r.deliveredCount),
      totalRetried: sum((r) => r.retriedCount),
      totalDeadLettered: sum((r) => r.deadLetteredCount),
      activeInFlight: this.dispatcher.inFlight,
      subscriptions: rows,
    };
  }

  /**
   * Asks for the depth of every queue at the same time, because each answer takes round trips to the broker.
   * Snapshots share a read that is still running, so a broker that hangs collects only one. Without an answer in
   * time there are no depths, which count as zero, as they do while the broker is unreachable.
   */
  private async queueDepths(): Promise<ReadonlyMap<string, QueueDepths> | undefined> {
    this.depthRead ??= this.readQueueDepths().finally(() => {
      this.depthRead = null;
    });
    const timeout = new AbortController();
    try {
      return await Promise.race([
        this.depthRead,
        delay(QUEUE_DEPTH_TIMEOUT_MS, undefined, { signal: timeout.signal, ref: false }),
      ]);
    } finally {
      timeout.abort();
    }
  }

  private async readQueueDepths(): Promise<ReadonlyMap<string, QueueDepths>> {
    return new Map(
      await Promise.all(
        this.subscriptions.all().map(async ({ name }): Promise<[string, QueueDepths]> => {
          const [pending, deadLetters] = await Promise.all([this.bus.pendingCount(name), this.bus.deadLetterCount(name)]);
          return [name, { pending, deadLetters }];
        }),
      ),
    );
  }

  /** Dead-lettered deliveries, newest first. */
  public getDeadLetters(): DeadLetterItem[] {
    return this.dispatcher.deadLetterList().sort((a, b) => b.failedAtUtc.localeCompare(a.failedAtUtc));
  }

  /** Runs the dead-lettered delivery's handler again in this process. */
  public replayDeadLetter(deadLetterId: string): Promise<ReplayOutcome> {
    return this.dispatcher.replay(deadLetterId, this.bus.transportName);
  }

  /** Moves a subscription's broker dead letters back to its queue; null for an unknown subscription. */
  public async redrive(subscriptionName: string): Promise<number | null> {
    return this.subscriptions.byName(subscriptionName) === undefined ? null : this.bus.redrive(subscriptionName);
  }

  public async waitForIdle(timeoutMs: number): Promise<boolean> {
    const deadline = Date.now() + Math.max(10, timeoutMs);
    while (Date.now() < deadline) {
      if (await this.isIdle()) {
        await delay(20);
        if (await this.isIdle()) {
          return true;
        }
      }
      await delay(15);
    }
    return false;
  }

  private async isIdle(): Promise<boolean> {
    if (this.dispatcher.inFlight > 0) {
      return false;
    }
    for (const sub of this.subscriptions.all()) {
      if ((await this.bus.pendingCount(sub.name)) > 0) {
        return false;
      }
    }
    return true;
  }
}
