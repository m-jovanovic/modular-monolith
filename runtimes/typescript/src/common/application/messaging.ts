import { type DomainError, type IDomainEvent } from "../domain/index.js";

export interface Clock {
  utcNow(): Date;
}

export interface CacheService {
  get<T>(key: string): T | undefined;
  set<T>(key: string, value: T, ttlMs: number): void;
  remove(key: string): void;
}

export interface DbQueryExecutor {
  query<TRow extends Record<string, unknown>>(
    sql: string,
    params?: readonly unknown[],
  ): Promise<readonly TRow[]>;
}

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

export class OrbitApplicationError extends Error {
  public readonly domainError: DomainError;
  public readonly operationName: string;

  public constructor(operationName: string, domainError: DomainError) {
    super(`Application operation '${operationName}' failed with '${domainError.code}': ${domainError.description}`);
    this.name = "OrbitApplicationError";
    this.operationName = operationName;
    this.domainError = domainError;
  }
}
