export interface IIntegrationEvent {
  readonly id: string;
  readonly eventTypeName: string;
  readonly occurredOnUtc: Date;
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

/** "OrderStockReservedIntegrationEvent" -> "order-stock-reserved". */
export function buildTopicName(eventTypeName: string): string {
  const suffix = "IntegrationEvent";
  let raw = eventTypeName.trim();
  if (raw.endsWith(suffix) && raw.length > suffix.length) {
    raw = raw.slice(0, raw.length - suffix.length);
  }
  return raw.replace(/(?<!^)([A-Z])/g, "-$1").toLowerCase();
}
