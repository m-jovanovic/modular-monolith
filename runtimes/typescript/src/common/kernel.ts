import { type DomainError, type IDomainEvent } from "./domain/index.js";

/** Returns the current time. Tests pass a fixed function; production uses systemClock. */
export type Clock = () => Date;

export const systemClock: Clock = () => new Date();

export interface PagedList<T> {
  readonly items: readonly T[];
  readonly page: number;
  readonly pageSize: number;
  readonly totalCount: number;
  readonly hasNextPage: boolean;
  readonly hasPreviousPage: boolean;
}

export function createPagedList<T>(
  items: readonly T[],
  page: number,
  pageSize: number,
  totalCount: number,
): PagedList<T> {
  return {
    items,
    page,
    pageSize,
    totalCount,
    hasNextPage: page * pageSize < totalCount,
    hasPreviousPage: page > 1,
  };
}

export interface DomainEventHandler<TEvent extends IDomainEvent = IDomainEvent> {
  readonly handlerName: string;
  readonly eventType: string;
  handle(domainEvent: TEvent): Promise<void>;
}


const UUID_REGEX = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const EMAIL_REGEX = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

export function isValidUuid(value: unknown): value is string {
  return typeof value === "string" && UUID_REGEX.test(value.trim());
}

export function isValidEmail(value: unknown): value is string {
  return typeof value === "string" && value.trim().length > 0 && EMAIL_REGEX.test(value.trim());
}

export class AppError extends Error {
  public readonly domainError: DomainError;
  public readonly operationName: string;

  public constructor(operationName: string, domainError: DomainError) {
    super(`Application operation '${operationName}' failed with '${domainError.code}': ${domainError.description}`);
    this.name = "AppError";
    this.operationName = operationName;
    this.domainError = domainError;
  }
}
