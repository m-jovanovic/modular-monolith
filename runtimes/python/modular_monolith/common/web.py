from __future__ import annotations

import logging
import math
import time
from collections.abc import Awaitable, Callable
from datetime import UTC, datetime
from decimal import Decimal
from typing import Any

from fastapi import Depends, FastAPI, HTTPException, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse, Response

from modular_monolith.common.auth import AuthContext
from modular_monolith.common.domain import Error, ErrorType, ValidationError

logger = logging.getLogger("modular_monolith.web")


def format_utc(dt: datetime | None) -> str | None:
    if dt is None:
        return None
    utc_dt = dt.astimezone(UTC) if dt.tzinfo is not None else dt.replace(tzinfo=UTC)
    return utc_dt.isoformat().replace("+00:00", "Z")


def to_money(value: Decimal | float | int) -> float:
    if isinstance(value, Decimal):
        return float(round(value, 2))
    return round(float(value), 2)


def problem_response(error: Error) -> JSONResponse:
    if error.error_type in (ErrorType.VALIDATION, ErrorType.PROBLEM):
        status_code = 400
        rfc_type = "https://tools.ietf.org/html/rfc7231#section-6.5.1"
        title = error.code
        detail = error.description
    elif error.error_type == ErrorType.NOT_FOUND:
        status_code = 404
        rfc_type = "https://tools.ietf.org/html/rfc7231#section-6.5.4"
        title = error.code
        detail = error.description
    elif error.error_type == ErrorType.CONFLICT:
        status_code = 409
        rfc_type = "https://tools.ietf.org/html/rfc7231#section-6.5.8"
        title = error.code
        detail = error.description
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


def no_content_response() -> Response:
    return Response(status_code=204)


def register_exception_handlers(app: FastAPI) -> None:
    @app.exception_handler(RequestValidationError)
    async def _handle_validation_error(_request: Request, exc: RequestValidationError) -> JSONResponse:
        validation_items: list[Error] = []
        for err in exc.errors():
            loc_parts = [str(p) for p in err.get("loc", ()) if p != "body"]
            field_label = ".".join(loc_parts) if loc_parts else "Request"
            msg = str(err.get("msg", "Invalid value."))
            validation_items.append(Error.validation(f"{field_label}.Invalid", msg))
        if not validation_items:
            validation_items.append(Error.validation("Request.Invalid", "Invalid request payload."))
        return problem_response(ValidationError.create(validation_items))

    @app.exception_handler(HTTPException)
    async def _handle_http_exception(_request: Request, exc: HTTPException) -> Response:
        if exc.status_code in (401, 403, 429):
            return Response(status_code=exc.status_code, headers=exc.headers)
        if exc.status_code == 404:
            return problem_response(Error.not_found("General.NotFound", str(exc.detail or "Resource not found.")))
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

    @app.exception_handler(Exception)
    async def _handle_unhandled_exception(request: Request, exc: Exception) -> JSONResponse:
        logger.error("Unhandled exception on %s %s", request.method, request.url.path, exc_info=exc)
        return problem_response(Error.failure("Server.Failure", "An unexpected error occurred."))


async def require_authenticated(request: Request) -> AuthContext:
    resolver: Callable[[Request], Awaitable[AuthContext | None]] = request.app.state.auth_resolver
    ctx = await resolver(request)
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

    def __init__(self, permit_limit: int, window_seconds: int) -> None:
        self._permits = max(1, permit_limit)
        self._window = float(max(1, window_seconds))
        self._windows: dict[str, tuple[float, int]] = {}

    def _try_acquire(self, key: str, now: float) -> float | None:
        """Returns None when allowed, else the seconds until the window resets."""
        start, count = self._windows.get(key, (now, 0))
        if now - start >= self._window:
            start, count = now, 0
        if count >= self._permits:
            return start + self._window - now
        if len(self._windows) > 10_000:
            self._windows = {k: w for k, w in self._windows.items() if now - w[0] < self._window}
        self._windows[key] = (start, count + 1)
        return None

    async def __call__(self, request: Request) -> None:
        key = request.client.host if request.client else "unknown"
        retry_after = self._try_acquire(key, time.monotonic())
        if retry_after is not None:
            raise RateLimitExceeded(max(1, math.ceil(retry_after)))


class RateLimitExceeded(Exception):
    def __init__(self, retry_after_seconds: int) -> None:
        super().__init__("Too many attempts.")
        self.retry_after_seconds = retry_after_seconds
