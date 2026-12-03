import { randomUUID } from "node:crypto";

export interface IDomainEvent {
  readonly id: string;
  readonly eventType: string;
  readonly occurredOnUtc: Date;
}

export function newUuid(): string {
  return randomUUID();
}

export function roundMoney(amount: number): number {
  return Math.round((amount + Number.EPSILON) * 100) / 100;
}

export function formatDateStampUtc(date: Date): string {
  const year = date.getUTCFullYear().toString().padStart(4, "0");
  const month = (date.getUTCMonth() + 1).toString().padStart(2, "0");
  const day = date.getUTCDate().toString().padStart(2, "0");
  return `${year}${month}${day}`;
}

export function compactUuidPrefixUpper(uuid: string, length: number): string {
  return uuid.replace(/-/g, "").slice(0, length).toUpperCase();
}

export abstract class Entity {
  private readonly _domainEvents: IDomainEvent[] = [];

  public get domainEvents(): readonly IDomainEvent[] {
    return this._domainEvents;
  }

  protected raise<TEvent extends IDomainEvent>(domainEvent: TEvent): void {
    this._domainEvents.push(domainEvent);
  }

  public pullDomainEvents(): IDomainEvent[] {
    const copy = [...this._domainEvents];
    this._domainEvents.length = 0;
    return copy;
  }

  public clearDomainEvents(): void {
    this._domainEvents.length = 0;
  }
}
