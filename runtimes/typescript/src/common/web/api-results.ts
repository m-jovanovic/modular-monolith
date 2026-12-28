import type { Context, MiddlewareHandler } from "hono";
import { bodyLimit } from "hono/body-limit";
import type { ContentfulStatusCode } from "hono/utils/http-status";
import type { AuthenticatedPrincipal } from "../auth/auth.js";
import { type DomainError, ErrorType, type ErrorTypeValue, Errors, Money, type Result, isValidationError } from "../domain/index.js";
import { INT32_MAX, INT32_MIN, isValidUuid } from "../kernel.js";

export interface AppHttpEnv {
  Variables: {
    principal?: AuthenticatedPrincipal;
  };
}

export interface ProblemDetailsPayload {
  readonly type: string;
  readonly title: string;
  readonly status: number;
  readonly detail: string;
  readonly errors?: readonly DomainError[];
}

const RFC7231 = "https://tools.ietf.org/html/rfc7231";
const PROBLEM_BY_ERROR_TYPE: Readonly<Record<ErrorTypeValue, readonly [status: ContentfulStatusCode, type: string]>> = {
  [ErrorType.Failure]: [500, `${RFC7231}#section-6.6.1`],
  [ErrorType.Validation]: [400, `${RFC7231}#section-6.5.1`],
  [ErrorType.Problem]: [400, `${RFC7231}#section-6.5.1`],
  [ErrorType.NotFound]: [404, `${RFC7231}#section-6.5.4`],
  [ErrorType.Conflict]: [409, `${RFC7231}#section-6.5.8`],
};

export function toProblemDetails(error: DomainError): {
  status: ContentfulStatusCode;
  body: ProblemDetailsPayload;
} {
  const [status, type] = PROBLEM_BY_ERROR_TYPE[error.type];
  const isFailure = error.type === ErrorType.Failure;
  const body: ProblemDetailsPayload = {
    type,
    title: isFailure ? "Server failure" : error.code,
    status,
    detail: isFailure ? "An unexpected error occurred." : error.description,
    ...(isValidationError(error) && { errors: error.errors }),
  };
  return { status, body };
}

export function problemResponse(c: Context<AppHttpEnv>, error: DomainError): Response {
  const { status, body } = toProblemDetails(error);
  return c.json(body, status, {
    "Content-Type": "application/problem+json; charset=utf-8",
  });
}

export function resultProblemResponse<T>(c: Context<AppHttpEnv>, result: Result<T>): Response {
  if (result.isSuccess) {
    throw new Error("Cannot convert a successful Result into a ProblemDetails response.");
  }
  return problemResponse(c, result.error);
}

/**
 * The JSON type each request field must have. `string` fields accept null (it means ""); a trailing `?` lets a
 * number, boolean or UUID be null. An `integer` must fit in 32 bits, like the `integer` column it is stored in. A one-element array describes a list of objects.
 */
export type BodyField =
  | "string"
  | "password"
  | "number"
  | "number?"
  | "money"
  | "integer"
  | "integer?"
  | "boolean"
  | "uuid"
  | readonly [BodySchema];
export interface BodySchema {
  readonly [field: string]: BodyField;
}

function invalidJson(): Result<never> {
  return {
    isSuccess: false,
    isFailure: true,
    error: Errors.validation([
      Errors.validationItem("Request.InvalidJson", "The request body is not valid JSON for this endpoint."),
    ]),
  };
}

/** A JSON number together with its exact source text, so money never passes through a binary double. */
class JsonNumber {
  public constructor(public readonly value: number, public readonly source: string) {}
}

function fieldMatches(kind: BodyField & string, value: unknown): boolean {
  if (value === null) {
    return kind === "string" || kind === "password" || kind.endsWith("?");
  }
  if (kind === "money") {
    return value instanceof JsonNumber;
  }
  const plain = value instanceof JsonNumber ? value.value : value;
  switch (kind) {
    case "string":
      // PostgreSQL text cannot store NUL. Lone surrogates would silently change during UTF-8 encoding.
      return typeof plain === "string" && !/[\0\uD800-\uDFFF]/u.test(plain);
    case "password":
      // Hashed, never stored, so a NUL is allowed.
      return typeof plain === "string" && !/[\uD800-\uDFFF]/u.test(plain);
    case "number":
    case "number?":
      return typeof plain === "number";
    case "integer":
    case "integer?":
      return Number.isInteger(plain) && (plain as number) >= INT32_MIN && (plain as number) <= INT32_MAX;
    case "boolean":
      return typeof value === "boolean";
    default:
      return isValidUuid(value);
  }
}

/** Reads the schema's fields (matched case-insensitively), or undefined when one has the wrong JSON type. */
function readObject(value: unknown, schema: BodySchema): Record<string, unknown> | undefined {
  if (value === null || typeof value !== "object" || Array.isArray(value) || value instanceof JsonNumber) {
    return undefined;
  }
  const byLowerKey = new Map(Object.entries(value).map(([key, v]) => [key.toLowerCase(), v] as const));
  const result: Record<string, unknown> = {};
  for (const [field, kind] of Object.entries(schema)) {
    const lower = field.toLowerCase();
    if (!byLowerKey.has(lower)) {
      continue;
    }
    const fieldValue = byLowerKey.get(lower);
    if (typeof kind !== "string") {
      if (fieldValue === null) {
        result[field] = null;
        continue;
      }
      if (!Array.isArray(fieldValue)) return undefined;
      const items = [];
      for (const item of fieldValue) {
        const parsed = readObject(item, kind[0]);
        if (!parsed) return undefined;
        items.push(parsed);
      }
      result[field] = items;
      continue;
    }
    if (!fieldMatches(kind, fieldValue)) {
      return undefined;
    }
    result[field] = fieldValue instanceof JsonNumber
      ? kind === "money" ? Money.of(fieldValue.source) : fieldValue.value
      : fieldValue;
  }
  return result;
}

/**
 * Parses a JSON object body against `schema`. A missing body (unless `allowEmpty`), malformed JSON, or a field of
 * the wrong JSON type is a 400 `Request.InvalidJson` (spec §5.1). Missing fields stay undefined.
 */
export async function parseJsonBody<T extends Record<string, unknown>>(
  c: Context<AppHttpEnv>,
  schema: BodySchema,
  allowEmpty = false,
): Promise<Result<T>> {
  let rawText: string;
  try {
    rawText = new TextDecoder("utf-8", { fatal: true }).decode(await c.req.arrayBuffer());
  } catch (err) {
    if (err instanceof TypeError && (err as NodeJS.ErrnoException).code === "ERR_ENCODING_INVALID_ENCODED_DATA") {
      return invalidJson();
    }
    throw err;
  }
  if (rawText.trim().length === 0) {
    return allowEmpty ? { isSuccess: true, isFailure: false, value: {} as T } : invalidJson();
  }
  let parsed: unknown;
  try {
    // Every number keeps its source text: a `money` field is read from it exactly (12.3450000000000001 is above
    // the midpoint and rounds up), every other number uses its value.
    parsed = JSON.parse(rawText, (_key: string, value: unknown, context?: { source?: string }) =>
      typeof value === "number" && context?.source !== undefined ? new JsonNumber(value, context.source) : value);
  } catch {
    return invalidJson();
  }
  const value = readObject(parsed, schema);
  return value === undefined ? invalidJson() : { isSuccess: true, isFailure: false, value: value as T };
}

/** Answers 204 for a command that succeeded, or its error as a problem. */
export function noContent(c: Context<AppHttpEnv>, result: Result<void>): Response {
  return result.isFailure ? resultProblemResponse(c, result) : c.body(null, 204);
}

/** Answers 404 when a path id is not a UUID. Goes after `requirePermission`, so 401 and 403 win. */
export function uuidParam(name: string): MiddlewareHandler<AppHttpEnv> {
  return async (c, next) => {
    if (!isValidUuid(c.req.param(name))) {
      return c.body(null, 404);
    }
    return next();
  };
}

/**
 * Refuses query text that a PostgreSQL text parameter cannot hold (NUL, a lone surrogate or invalid UTF-8) with the
 * same 400 as an unreadable body.
 */
export function storableQuery(): MiddlewareHandler<AppHttpEnv> {
  return async (c, next) => {
    // A percent sign that starts no escape is ordinary text.
    const query = new URL(c.req.url).search.replace(/%(?![0-9a-f]{2})/gi, "%25");
    try {
      if (!/[\0\uD800-\uDFFF]/u.test(decodeURIComponent(query))) {
        return next();
      }
    } catch {
      // Percent-encoded bytes that are not UTF-8.
    }
    return resultProblemResponse(c, invalidJson());
  };
}

/** The largest request body any endpoint reads; a bigger one is refused before it is buffered. */
export const MAX_REQUEST_BODY_BYTES = 1024 * 1024;

/** Answers 413 `Request.TooLarge` for a body over `maxBytes`, whether or not it declares a Content-Length. */
export function requestBodyLimit(maxBytes: number = MAX_REQUEST_BODY_BYTES): MiddlewareHandler<AppHttpEnv> {
  const tooLarge = (c: Context) =>
    c.json(
      {
        type: "https://tools.ietf.org/html/rfc9110#section-15.5.14",
        title: "Request.TooLarge",
        status: 413,
        detail: `The request body must be ${maxBytes} bytes or fewer.`,
      },
      413,
      { "Content-Type": "application/problem+json; charset=utf-8" },
    );
  const limitUndeclaredBody = bodyLimit({ maxSize: maxBytes, onError: tooLarge });
  return async (c, next) => {
    // Hono's limit looks at `raw.body`, which makes @hono/node-server build a full Request even for a GET. The
    // declared length answers for almost every request; only a body without one has to be counted as it is read.
    const declared = c.req.header("content-length");
    if (declared !== undefined && !/^\d+$/.test(declared)) {
      // Hono trusts any Content-Length it can see and skips the byte count.
      c.req.raw.headers.delete("content-length");
      return limitUndeclaredBody(c, next);
    }
    if (c.req.header("transfer-encoding") !== undefined) {
      return limitUndeclaredBody(c, next);
    }
    if (declared !== undefined && Number(declared) > maxBytes) {
      return tooLarge(c);
    }
    if (declared === undefined && c.req.method !== "GET" && c.req.method !== "HEAD") {
      return limitUndeclaredBody(c, next);
    }
    return next();
  };
}

/** The 404 `General.NotFound` / 405 `General.MethodNotAllowed` body for an unknown route, method or path id. */
export function routingProblemResponse(status: 404 | 405): Response {
  const body =
    status === 405
      ? {
          type: "https://tools.ietf.org/html/rfc9110#section-15.5.6",
          title: "General.MethodNotAllowed",
          status,
          detail: "The HTTP method is not allowed for this resource.",
        }
      : {
          type: "https://tools.ietf.org/html/rfc9110#section-15.5.5",
          title: "General.NotFound",
          status,
          detail: "The requested resource was not found.",
        };
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/problem+json; charset=utf-8" },
  });
}

/** A 503 `General.ServiceUnavailable` body for a dependency that is unreachable right now. */
export function serviceUnavailableResponse(c: Context<AppHttpEnv>, detail: string): Response {
  return c.json(
    {
      type: "https://tools.ietf.org/html/rfc7231#section-6.6.4",
      title: "General.ServiceUnavailable",
      status: 503,
      detail,
    },
    503,
    { "Content-Type": "application/problem+json; charset=utf-8" },
  );
}

/** True when `path` is mapped for some method other than `method`, so the request deserves a 405, not a 404. */
export function isMappedForAnotherMethod(
  routes: readonly { readonly method: string; readonly path: string }[],
  method: string,
  path: string,
): boolean {
  return routes.some((route) => {
    if (route.method === "ALL" || route.method === method) {
      return false;
    }
    const pattern = route.path.replace(/[.*+?^${}()|[\]\\]/g, "\\$&").replace(/:\w+/g, "[^/]+");
    return new RegExp(`^${pattern}$`).test(path);
  });
}

export function requirePermission(permission: string): MiddlewareHandler<AppHttpEnv> {
  return async (c, next) => {
    const principal = c.get("principal");
    if (!principal) {
      return c.body(null, 401);
    }
    if (!principal.permissions.has(permission)) {
      return c.body(null, 403);
    }
    await next();
    return;
  };
}
