import type { IDomainEvent } from "../domain/index.js";
import type { DomainEventHandler } from "../kernel.js";
import { toIsoUtc } from "../timestamps.js";

export interface IIntegrationEvent {
  readonly id: string;
  readonly eventTypeName: string;
  readonly occurredOnUtc: Date;
}

/** RabbitMQ and the inbox must agree on the instant that orders competing profile updates. */
export function serializeIntegrationEvent(event: IIntegrationEvent): string {
  return JSON.stringify({ ...event, occurredOnUtc: toIsoUtc(event.occurredOnUtc) });
}

export interface IIntegrationEventHandler<TEvent extends IIntegrationEvent = IIntegrationEvent> {
  readonly handlerTypeName: string;
  handle(event: TEvent): Promise<void>;
}

/**
 * Publishes integration events to topic subscriptions. Two transports implement it:
 * InMemoryEventBus (bounded in-process channels) and RabbitMqEventBus (durable broker queues).
 */
export interface IEventBus {
  readonly transportName: string;
  publish<TEvent extends IIntegrationEvent>(event: TEvent): Promise<void>;
  pendingCount(subscriptionName: string): Promise<number>;
  /** How many messages wait in the subscription's broker dead-letter queue. */
  deadLetterCount(subscriptionName: string): Promise<number>;
  /**
   * Moves the messages in the subscription's broker dead-letter queue back to its queue and resolves to how
   * many it moved. The in-memory transport has no such queue.
   */
  redrive(subscriptionName: string): Promise<number>;
  start(): void;
  stop(): Promise<void>;
}

/** Handles a module's domain event by publishing the integration event `toIntegrationEvent` maps it to. */
export function publishAs<TEvent extends IDomainEvent>(
  eventBus: IEventBus,
  eventType: string,
  toIntegrationEvent: (domainEvent: TEvent) => IIntegrationEvent,
): DomainEventHandler<TEvent> {
  return {
    handlerName: `${eventType}Handler`,
    eventType,
    handle: (domainEvent) => eventBus.publish(toIntegrationEvent(domainEvent)),
  };
}

/** "OrderStockReservedIntegrationEvent" -> "order-stock-reserved". */
export function buildTopicName(eventTypeName: string): string {
  const suffix = "IntegrationEvent";
  let raw = eventTypeName.trim();
  if (raw.endsWith(suffix) && raw.length > suffix.length) {
    raw = raw.slice(0, raw.length - suffix.length);
  }
  return raw.replace(/(?<!^)([A-Z])/g, "-$1").toLowerCase();
}
