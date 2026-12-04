import type { IIntegrationEvent, IIntegrationEventHandler } from "../application/index.js";
import { BoundedAsyncChannel } from "./bounded-channel.js";

export interface IntegrationEventEnvelope {
  readonly acknowledge?: (error?: Error) => void;
  readonly event: IIntegrationEvent;
  readonly topicName: string;
  readonly traceParent: string | null;
  readonly publishedAtUtc: Date;
}

export function buildTopicName(eventTypeName: string): string {
  const suffix = "IntegrationEvent";
  let raw = eventTypeName.trim();
  if (raw.endsWith(suffix) && raw.length > suffix.length) {
    raw = raw.slice(0, raw.length - suffix.length);
  }

  let result = "";
  for (let i = 0; i < raw.length; i += 1) {
    const ch = raw[i]!;
    const lower = ch.toLowerCase();
    const isUpper = ch !== lower && ch === ch.toUpperCase();
    if (i > 0 && isUpper) {
      result += `-${lower}`;
    } else {
      result += lower;
    }
  }
  return result;
}

export class SubscriptionChannel {
  public readonly eventTypeName: string;
  public readonly topicName: string;
  public readonly subscriptionName: string;
  public readonly handlerTypeName: string;
  public readonly handlerFactory: () => IIntegrationEventHandler;
  public readonly channel: BoundedAsyncChannel<IntegrationEventEnvelope>;

  private _deliveredCount = 0;
  private _retriedCount = 0;
  private _deadLetteredCount = 0;

  public constructor(params: {
    eventTypeName: string;
    topicName: string;
    subscriptionName: string;
    handlerTypeName: string;
    handlerFactory: () => IIntegrationEventHandler;
    capacity: number;
  }) {
    this.eventTypeName = params.eventTypeName;
    this.topicName = params.topicName;
    this.subscriptionName = params.subscriptionName;
    this.handlerTypeName = params.handlerTypeName;
    this.handlerFactory = params.handlerFactory;
    this.channel = new BoundedAsyncChannel<IntegrationEventEnvelope>(params.capacity);
  }

  public get pendingCount(): number {
    return this.channel.pendingCount;
  }

  public get deliveredCount(): number {
    return this._deliveredCount;
  }

  public get retriedCount(): number {
    return this._retriedCount;
  }

  public get deadLetteredCount(): number {
    return this._deadLetteredCount;
  }

  public recordDelivered(): void {
    this._deliveredCount += 1;
  }

  public recordRetry(): void {
    this._retriedCount += 1;
  }

  public recordDeadLetter(): void {
    this._deadLetteredCount += 1;
  }
}

interface SubscriptionDescriptor {
  readonly eventTypeName: string;
  readonly topicName: string;
  readonly subscriptionName: string;
  readonly handlerTypeName: string;
  readonly handlerFactory: () => IIntegrationEventHandler;
}

export class TopicSubscriptionRegistry {
  private readonly descriptors: SubscriptionDescriptor[] = [];
  private routesByEventType: ReadonlyMap<string, readonly SubscriptionChannel[]> | null = null;
  private routesByTopic: ReadonlyMap<string, readonly SubscriptionChannel[]> | null = null;
  private allChannels: readonly SubscriptionChannel[] = [];

  public subscribe<TEvent extends IIntegrationEvent>(params: {
    eventTypeName: TEvent["eventTypeName"];
    subscriptionName: string;
    handlerTypeName: string;
    handlerFactory: () => IIntegrationEventHandler<TEvent>;
  }): void {
    const trimmedName = params.subscriptionName.trim();
    if (!trimmedName) {
      throw new Error("Subscription name is required.");
    }

    if (this.routesByEventType !== null) {
      throw new Error(
        `Cannot register subscription '${trimmedName}' after the EventBus routing table has been frozen.`,
      );
    }

    const duplicate = this.descriptors.some(
      (d) =>
        d.eventTypeName === params.eventTypeName &&
        d.subscriptionName.toLowerCase() === trimmedName.toLowerCase(),
    );
    if (duplicate) {
      return;
    }

    const topicName = buildTopicName(params.eventTypeName);
    this.descriptors.push({
      eventTypeName: params.eventTypeName,
      topicName,
      subscriptionName: trimmedName,
      handlerTypeName: params.handlerTypeName,
      handlerFactory: () => params.handlerFactory() as IIntegrationEventHandler,
    });
  }

  public ensureFrozen(channelCapacity: number): readonly SubscriptionChannel[] {
    if (this.routesByEventType !== null) {
      return this.allChannels;
    }

    const channels = this.descriptors.map(
      (d) =>
        new SubscriptionChannel({
          eventTypeName: d.eventTypeName,
          topicName: d.topicName,
          subscriptionName: d.subscriptionName,
          handlerTypeName: d.handlerTypeName,
          handlerFactory: d.handlerFactory,
          capacity: channelCapacity,
        }),
    );

    const byEvent = new Map<string, SubscriptionChannel[]>();
    const byTopic = new Map<string, SubscriptionChannel[]>();

    for (const ch of channels) {
      const eventList = byEvent.get(ch.eventTypeName) ?? [];
      eventList.push(ch);
      byEvent.set(ch.eventTypeName, eventList);

      const topicList = byTopic.get(ch.topicName) ?? [];
      topicList.push(ch);
      byTopic.set(ch.topicName, topicList);
    }

    const frozenByEvent = new Map<string, readonly SubscriptionChannel[]>();
    for (const [k, list] of byEvent.entries()) {
      frozenByEvent.set(k, Object.freeze([...list]));
    }

    const frozenByTopic = new Map<string, readonly SubscriptionChannel[]>();
    for (const [k, list] of byTopic.entries()) {
      frozenByTopic.set(k, Object.freeze([...list]));
    }

    this.allChannels = Object.freeze([...channels]);
    this.routesByEventType = frozenByEvent;
    this.routesByTopic = frozenByTopic;

    return this.allChannels;
  }

  public getSubscriptionsForEvent(
    eventTypeName: string,
    channelCapacity: number,
  ): readonly SubscriptionChannel[] {
    this.ensureFrozen(channelCapacity);
    return this.routesByEventType?.get(eventTypeName) ?? [];
  }

  public getSubscriptionsForTopic(
    topicName: string,
    channelCapacity: number,
  ): readonly SubscriptionChannel[] {
    this.ensureFrozen(channelCapacity);
    return this.routesByTopic?.get(topicName) ?? [];
  }
}
