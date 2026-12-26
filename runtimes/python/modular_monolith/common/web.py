from __future__ import annotations

import json
import logging
import math
import time
from collections.abc import Awaitable, Callable
from datetime import UTC, datetime
from decimal import MAX_EMAX, Decimal, InvalidOperation
from typing import Annotated, Any, TypeVar
from uuid import UUID

from fastapi import Depends, FastAPI, HTTPException, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse, Response
from pydantic import BaseModel, BeforeValidator, StringConstraints, WithJsonSchema, model_validator
from starlette.datastructures import Headers
from starlette.exceptions import HTTPException as StarletteHTTPException
from starlette.types import ASGIApp, Message, Receive, Scope, Send

from modular_monolith.common.auth import AuthContext
from modular_monolith.common.domain import Error, ErrorType, ValidationError
from modular_monolith.common.serialization import to_json
from modular_monolith.common.trusted_proxies import TrustedProxies

logger = logging.getLogger("modular_monolith.web")


def format_utc(dt: datetime | None) -> str | None:
    if dt is None:
        return None
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=UTC)
    text = dt.isoformat()
    # The database session is in UTC, so almost every timestamp already is and needs no conversion.
    if not text.endswith("+00:00"):
        text = dt.astimezone(UTC).isoformat()
    return text[:-6] + "Z"


_CENT = Decimal("0.01")


def to_money(value: Decimal | float | int) -> Decimal:
    """An amount rounded to cents, kept exact: ``ExactJSONResponse`` writes it as a JSON number."""
    amount = value if isinstance(value, Decimal) else Decimal(str(value))
    return amount.quantize(_CENT)


class ExactJSONResponse(JSONResponse):
    """A JSON response that writes Decimal amounts as exact JSON numbers, never through a binary float."""

    def render(self, content: Any) -> bytes:
        return to_json(content).encode("utf-8")


def problem_response(error: Error) -> JSONResponse:
    title = error.code
    detail = error.description
    if error.error_type in (ErrorType.VALIDATION, ErrorType.PROBLEM):
        status_code = 400
        rfc_type = "https://tools.ietf.org/html/rfc7231#section-6.5.1"
    elif error.error_type == ErrorType.NOT_FOUND:
        status_code = 404
        rfc_type = "https://tools.ietf.org/html/rfc7231#section-6.5.4"
    elif error.error_type == ErrorType.CONFLICT:
        status_code = 409
        rfc_type = "https://tools.ietf.org/html/rfc7231#section-6.5.8"
    else:
        status_code = 500
        rfc_type = "https://tools.ietf.org/html/rfc7231#section-6.6.1"
        title = "Server failure"
        detail = "An unexpected error occurred."

    body: dict[str, Any] = {
        "type": rfc_type,
        "title": title,
        "status": status_code,
        "detail": detail,
    }
    if isinstance(error, ValidationError):
        body["errors"] = [
            {
                "code": e.code,
                "description": e.description,
                "type": int(e.error_type),
            }
            for e in error.errors
        ]

    return JSONResponse(status_code=status_code, content=body, media_type="application/problem+json")


def routing_problem_response(status_code: int, headers: dict[str, str] | None = None) -> JSONResponse:
    """The 404 ``General.NotFound`` / 405 ``General.MethodNotAllowed`` body for an unknown route, method or id."""
    if status_code == 405:
        body = {
            "type": "https://tools.ietf.org/html/rfc9110#section-15.5.6",
            "title": "General.MethodNotAllowed",
            "status": 405,
            "detail": "The HTTP method is not allowed for this resource.",
        }
    else:
        body = {
            "type": "https://tools.ietf.org/html/rfc9110#section-15.5.5",
            "title": "General.NotFound",
            "status": 404,
            "detail": "The requested resource was not found.",
        }
    return JSONResponse(status_code=status_code, content=body, media_type="application/problem+json", headers=headers)


def service_unavailable_response(detail: str) -> JSONResponse:
    """The 503 ``General.ServiceUnavailable`` body for a dependency that is unreachable right now."""
    return JSONResponse(
        status_code=503,
        content={
            "type": "https://tools.ietf.org/html/rfc7231#section-6.6.4",
            "title": "General.ServiceUnavailable",
            "status": 503,
            "detail": detail,
        },
        media_type="application/problem+json",
    )


MAX_REQUEST_BODY_BYTES = 1024 * 1024
"""The largest request body any endpoint accepts. The biggest real one, an order with its lines, is a few KB."""


def payload_too_large_response() -> JSONResponse:
    return JSONResponse(
        status_code=413,
        content={
            "type": "https://tools.ietf.org/html/rfc9110#section-15.5.14",
            "title": "Request.TooLarge",
            "status": 413,
            "detail": f"The request body must not exceed {MAX_REQUEST_BODY_BYTES} bytes.",
        },
        media_type="application/problem+json",
    )


class RequestBodyLimitMiddleware:
    """Answers 413 to a request body over `max_bytes` before the application buffers it.

    A larger `Content-Length` is refused before the application runs. A body sent without one (chunked) is
    counted as it arrives, and reading past the limit raises a 413 `HTTPException`, which FastAPI passes
    through from its body parsing to the exception handlers. A plain ASGI middleware, like
    `W3cTracingMiddleware`, so the body is not copied through a second task."""

    def __init__(self, app: ASGIApp, max_bytes: int = MAX_REQUEST_BODY_BYTES) -> None:
        self._app = app
        self._max_bytes = max_bytes

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http":
            await self._app(scope, receive, send)
            return

        declared = Headers(scope=scope).get("content-length")
        if declared is not None and declared.isdigit() and int(declared) > self._max_bytes:
            await payload_too_large_response()(scope, receive, send)
            return

        received = 0

        async def receive_limited() -> Message:
            nonlocal received
            message = await receive()
            if message["type"] == "http.request":
                received += len(message.get("body", b""))
                if received > self._max_bytes:
                    raise StarletteHTTPException(status_code=413)
            return message

        await self._app(scope, receive_limited, send)


def _require_json_number(value: object) -> object:
    if isinstance(value, bool) or not isinstance(value, int | float | Decimal):
        raise ValueError("Expected a JSON number.")
    return value


def _exact_number(text: str) -> Decimal:
    value = Decimal(text)
    # Without its C accelerator, the decimal module accepts an exponent it cannot calculate with.
    if abs(value.adjusted()) > MAX_EMAX:
        raise ValueError("The number is out of range.")
    return value


JsonDecimal = Annotated[Decimal, BeforeValidator(_require_json_number), WithJsonSchema({"type": "number"})]
"""A decimal that must arrive as a JSON number (never a string)."""

QueryText = Annotated[str, StringConstraints(pattern=r"^[^\x00]*$")]
"""PostgreSQL text parameters cannot contain a NUL character."""

EMPTY_UUID = UUID(int=0)

_RequestModelT = TypeVar("_RequestModelT", bound=BaseModel)


def exact_json_schema(model: type[BaseModel], *required: str) -> dict[str, Any]:
    """FastAPI cannot infer a body for a dependency that consumes the raw request."""
    schema = model.model_json_schema()
    schema["required"] = list(required)
    for name in required:
        schema["properties"][name].pop("default", None)
    return {"requestBody": {"required": True, "content": {"application/json": {"schema": schema}}}}


def exact_json_body(model: type[_RequestModelT]) -> Callable[[Request], Awaitable[_RequestModelT]]:
    """A body dependency that reads JSON numbers exactly (as ``Decimal``): FastAPI's own body parsing reads
    them as binary floats, so 12.3450000000000001 would become 12.345 and 90071992547409.93 would lose its cents.
    Malformed JSON or a field of the wrong type is ``Request.InvalidJson``, as for any other body."""

    async def read(request: Request) -> _RequestModelT:
        try:
            data = json.loads(await request.body(), parse_float=_exact_number)
            return model.model_validate(data)
        except (ValueError, InvalidOperation, RecursionError) as exc:
            raise RequestValidationError([{"loc": ("body",), "msg": str(exc), "type": "value_error"}]) from exc

    return read


class RequestModel(BaseModel):
    """A request body read per spec 5.1: values must have the right JSON type (use ``StrictStr``, ``StrictInt``,
    ``StrictBool``, ``JsonDecimal``), a missing field takes its default, and a null string means ``""``.
    Null for a number, boolean or UUID stays an error, which surfaces as ``Request.InvalidJson``."""

    @model_validator(mode="before")
    @classmethod
    def _validate_strings(cls, data: Any) -> Any:
        if not isinstance(data, dict):
            return data
        # Passwords are hashed as bytes. The other fields may reach PostgreSQL as text.
        for key, value in data.items():
            if key in cls.model_fields and key != "password" and isinstance(value, str) and "\0" in value:
                raise ValueError("Text cannot contain NUL characters.")
        plain_strings = {name for name, field in cls.model_fields.items() if field.annotation is str}
        return {key: "" if value is None and key in plain_strings else value for key, value in data.items()}


def no_content_response() -> Response:
    return Response(status_code=204)


class UnhandledExceptionMiddleware:
    """Answers 500 to an unexpected exception inside the other middleware, so the response still gets its CORS and
    `traceparent` headers and is counted in the request metric. The exception is raised again afterwards, which marks
    the server span as failed. Starlette runs a handler for `Exception` outside all of them."""

    def __init__(self, app: ASGIApp) -> None:
        self._app = app

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        started = False

        async def send_tracked(message: Message) -> None:
            nonlocal started
            started = started or message["type"] == "http.response.start"
            await send(message)

        try:
            await self._app(scope, receive, send_tracked)
        except Exception as exc:
            if scope["type"] == "http":
                logger.error("Unhandled exception on %s %s", scope["method"], scope["path"], exc_info=exc)
                if not started:
                    error = Error.failure("Server.Failure", "An unexpected error occurred.")
                    await problem_response(error)(scope, receive, send_tracked)
            raise


def _unreadable_body_response() -> JSONResponse:
    return problem_response(
        ValidationError.create(
            [Error.validation("Request.InvalidJson", "The request body is not valid JSON for this endpoint.")]
        )
    )


def register_exception_handlers(app: FastAPI) -> None:
    """Call it before adding other middleware, which then runs around the 500 response."""
    app.add_middleware(UnhandledExceptionMiddleware)

    @app.exception_handler(RequestValidationError)
    async def _handle_validation_error(_request: Request, exc: RequestValidationError) -> JSONResponse:
        # A path id that is not a UUID matches no resource; any other unreadable input is Request.InvalidJson.
        if any(err.get("loc", ("",))[0] == "path" for err in exc.errors()):
            return routing_problem_response(404)
        return _unreadable_body_response()

    @app.exception_handler(StarletteHTTPException)
    async def _handle_http_exception(_request: Request, exc: StarletteHTTPException) -> Response:
        if exc.status_code in (401, 403, 429):
            return Response(status_code=exc.status_code, headers=exc.headers)
        if exc.status_code in (404, 405):
            return routing_problem_response(exc.status_code, exc.headers)
        if exc.status_code == 413:
            return payload_too_large_response()
        if exc.status_code == 400:
            # FastAPI's own body parsing: invalid UTF-8, nesting that is too deep or a number that is too long.
            return _unreadable_body_response()
        return problem_response(Error.problem("General.BadRequest", str(exc.detail or "Bad request.")))

    @app.exception_handler(RateLimitExceeded)
    async def _handle_rate_limited(_request: Request, exc: RateLimitExceeded) -> JSONResponse:
        return JSONResponse(
            status_code=429,
            content={
                "type": "https://tools.ietf.org/html/rfc6585#section-4",
                "title": "Too many requests",
                "status": 429,
                "detail": "Too many attempts. Try again later.",
            },
            media_type="application/problem+json",
            headers={"Retry-After": str(exc.retry_after_seconds)},
        )


async def optional_authentication(request: Request) -> AuthContext | None:
    """The caller of a public endpoint, or None without a valid token."""
    resolver: Callable[[Request], Awaitable[AuthContext | None]] = request.app.state.auth_resolver
    return await resolver(request)


async def require_authenticated(request: Request) -> AuthContext:
    ctx = await optional_authentication(request)
    if ctx is None:
        raise HTTPException(status_code=401, detail="Unauthorized")
    return ctx


def require_permission(permission: str) -> Callable[[AuthContext], Awaitable[AuthContext]]:
    async def _check(ctx: AuthContext = Depends(require_authenticated)) -> AuthContext:
        if permission not in ctx.permissions:
            raise HTTPException(status_code=403, detail="Forbidden")
        return ctx

    return _check


class FixedWindowRateLimiter:
    """A fixed-window limit per client IP, used on the anonymous login and register endpoints."""

    def __init__(
        self, permit_limit: int, window_seconds: int, trusted_proxies: TrustedProxies | None = None
    ) -> None:
        self._trusted_proxies = trusted_proxies or TrustedProxies()
        self._permits = max(1, permit_limit)
        self._window = float(max(1, window_seconds))
        self._windows: dict[str, tuple[float, int]] = {}
        self._next_sweep_at = 0.0

    def _try_acquire(self, key: str, now: float) -> float | None:
        """Returns None when allowed, else the seconds until the window resets."""
        start, count = self._windows.get(key, (now, 0))
        if now - start >= self._window:
            start, count = now, 0
        if count >= self._permits:
            return start + self._window - now
        if now >= self._next_sweep_at:
            self._windows = {k: w for k, w in self._windows.items() if now - w[0] < self._window}
            self._next_sweep_at = now + self._window
        self._windows[key] = (start, count + 1)
        return None

    async def __call__(self, request: Request) -> None:
        peer = request.client.host if request.client else "unknown"
        key = self._trusted_proxies.client_ip(peer, request.headers.get("x-forwarded-for"))
        retry_after = self._try_acquire(key, time.monotonic())
        if retry_after is not None:
            raise RateLimitExceeded(max(1, math.ceil(retry_after)))


class RateLimitExceeded(Exception):
    def __init__(self, retry_after_seconds: int) -> None:
        super().__init__("Too many attempts.")
        self.retry_after_seconds = retry_after_seconds
