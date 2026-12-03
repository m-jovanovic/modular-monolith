from __future__ import annotations

from collections.abc import Awaitable, Callable
from datetime import UTC, datetime
from decimal import Decimal
from typing import Any

from fastapi import Depends, FastAPI, HTTPException, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse, Response

from orbit.common.application import AuthContext
from orbit.common.domain import Error, ErrorType, ValidationError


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
    if error.error_type == ErrorType.VALIDATION:
        status_code = 400
        rfc_type = "https://tools.ietf.org/html/rfc7231#section-6.5.1"
        title = error.code
        detail = error.description
    elif error.error_type == ErrorType.PROBLEM:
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
        if exc.status_code in (401, 403):
            return Response(status_code=exc.status_code)
        if exc.status_code == 404:
            return problem_response(Error.not_found("General.NotFound", str(exc.detail or "Resource not found.")))
        return problem_response(Error.problem("General.BadRequest", str(exc.detail or "Bad request.")))

    @app.exception_handler(Exception)
    async def _handle_unhandled_exception(_request: Request, _exc: Exception) -> JSONResponse:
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
