import { type DomainError, Errors, type IDomainEvent, Result } from "../domain/index.js";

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

export interface CommandHandler<TCommand, TResult = void> {
  handle(command: TCommand): Promise<Result<TResult>>;
}

export interface QueryHandler<TQuery, TResponse> {
  handle(query: TQuery): Promise<Result<TResponse>>;
}

export interface DomainEventHandler<TEvent extends IDomainEvent = IDomainEvent> {
  readonly handlerName: string;
  readonly eventType: string;
  handle(domainEvent: TEvent): Promise<void>;
}

export type Validator<T> = (value: T) => readonly DomainError[];

export function withValidation<TCommand, TResult = void>(
  validator: Validator<TCommand>,
  inner: CommandHandler<TCommand, TResult>,
): CommandHandler<TCommand, TResult> {
  return {
    async handle(command: TCommand): Promise<Result<TResult>> {
      const failures = validator(command);
      if (failures.length > 0) {
        return Result.fail<TResult>(Errors.validation(failures));
      }
      return inner.handle(command);
    },
  };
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
