import type { Context, MiddlewareHandler } from "hono";
import type { ContentfulStatusCode } from "hono/utils/http-status";
import type { AuthenticatedPrincipal } from "../application/index.js";
import { type DomainError, ErrorType, Errors, type Result, isValidationError } from "../domain/index.js";

export interface OrbitHttpEnv {
  Variables: {
    principal?: AuthenticatedPrincipal;
    authError?: "missing" | "invalid";
  };
}

export interface ProblemDetailsPayload {
  readonly type: string;
  readonly title: string;
  readonly status: number;
  readonly detail: string;
  readonly errors?: readonly DomainError[];
}

export function toProblemDetails(error: DomainError): {
  status: ContentfulStatusCode;
  body: ProblemDetailsPayload;
} {
  let status: ContentfulStatusCode = 500;
  let type = "https://tools.ietf.org/html/rfc7231#section-6.6.1";
  let title = "Server failure";
  let detail = "An unexpected error occurred.";

  switch (error.type) {
    case ErrorType.Validation:
      status = 400;
      type = "https://tools.ietf.org/html/rfc7231#section-6.5.1";
      title = error.code;
      detail = error.description;
      break;
    case ErrorType.Problem:
      status = 400;
      type = "https://tools.ietf.org/html/rfc7231#section-6.5.1";
      title = error.code;
      detail = error.description;
      break;
    case ErrorType.NotFound:
      status = 404;
      type = "https://tools.ietf.org/html/rfc7231#section-6.5.4";
      title = error.code;
      detail = error.description;
      break;
    case ErrorType.Conflict:
      status = 409;
      type = "https://tools.ietf.org/html/rfc7231#section-6.5.8";
      title = error.code;
      detail = error.description;
      break;
    case ErrorType.Failure:
      status = 500;
      type = "https://tools.ietf.org/html/rfc7231#section-6.6.1";
      title = "Server failure";
      detail = "An unexpected error occurred.";
      break;
  }

  const body: ProblemDetailsPayload = isValidationError(error)
    ? {
        type,
        title,
        status,
        detail,
        errors: error.errors,
      }
    : {
        type,
        title,
        status,
        detail,
      };

  return { status, body };
}

export function problemResponse(c: Context<OrbitHttpEnv>, error: DomainError): Response {
  const { status, body } = toProblemDetails(error);
  return c.json(body, status, {
    "Content-Type": "application/problem+json; charset=utf-8",
  });
}

export function resultProblemResponse<T>(c: Context<OrbitHttpEnv>, result: Result<T>): Response {
  if (result.isSuccess) {
    throw new Error("Cannot convert a successful Result into a ProblemDetails response.");
  }
  return problemResponse(c, result.error);
}

export async function parseJsonBody<T extends Record<string, unknown>>(
  c: Context<OrbitHttpEnv>,
  allowEmpty = false,
): Promise<Result<T>> {
  const rawText = await c.req.text();
  if (!rawText || rawText.trim().length === 0) {
    if (allowEmpty) {
      return {
        isSuccess: true,
        isFailure: false,
        value: {} as T,
      };
    }
    return {
      isSuccess: false,
      isFailure: true,
      error: Errors.validation([
        Errors.validationItem("Request.BodyRequired", "A valid JSON request body is required."),
      ]),
    };
  }

  try {
    const parsed: unknown = JSON.parse(rawText);
    if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) {
      return {
        isSuccess: false,
        isFailure: true,
        error: Errors.validation([
          Errors.validationItem("Request.InvalidJson", "Request body must be a JSON object."),
        ]),
      };
    }
    return {
      isSuccess: true,
      isFailure: false,
      value: parsed as T,
    };
  } catch {
    return {
      isSuccess: false,
      isFailure: true,
      error: Errors.validation([
        Errors.validationItem("Request.InvalidJson", "Request body contains malformed JSON."),
      ]),
    };
  }
}

export function requirePermission(permission: string): MiddlewareHandler<OrbitHttpEnv> {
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
