import { AsyncLocalStorage } from "node:async_hooks";

export interface IIntegrationEvent {
  readonly id: string;
  readonly eventTypeName: string;
  readonly occurredOnUtc: Date;
}

export interface IIntegrationEventHandler<TEvent extends IIntegrationEvent = IIntegrationEvent> {
  readonly handlerTypeName: string;
  handle(event: TEvent): Promise<void>;
}

// Consumer acknowledgments are required before completing a durable outbox row.
export const outboxDelivery = new AsyncLocalStorage<boolean>();

export interface IEventBus {
  publish<TEvent extends IIntegrationEvent>(event: TEvent): Promise<void>;
}

export interface TopicSubscriptionTelemetry {
  readonly topicName: string;
  readonly eventTypeName: string;
  readonly subscriptionName: string;
  readonly handlerTypeName: string;
  readonly pendingMessages: number;
  readonly deliveredCount: number;
  readonly retriedCount: number;
  readonly deadLetteredCount: number;
}

export interface DeadLetterItem {
  readonly id: string;
  readonly eventId: string;
  readonly topicName: string;
  readonly subscriptionName: string;
  readonly errorMessage: string;
  readonly attempts: number;
  readonly failedAtUtc: string;
}

export interface EventBusDiagnosticsSnapshot {
  readonly totalPublished: number;
  readonly totalDelivered: number;
  readonly totalRetried: number;
  readonly totalDeadLettered: number;
  readonly activeInFlight: number;
  readonly subscriptions: readonly TopicSubscriptionTelemetry[];
  readonly deadLetters: readonly DeadLetterItem[];
}

export interface IEventBusDiagnostics {
  getSnapshot(): EventBusDiagnosticsSnapshot;
  replayDeadLetter(deadLetterId: string): Promise<boolean>;
  waitForIdle(timeoutMs: number): Promise<boolean>;
}
