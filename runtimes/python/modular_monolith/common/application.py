from __future__ import annotations

import re
import secrets
import time
from collections.abc import Callable, Iterator, Sequence
from contextlib import contextmanager
from contextvars import ContextVar
from dataclasses import dataclass, field
from datetime import datetime
from decimal import Decimal
from typing import Any, Generic, Protocol, TypeVar
from uuid import UUID

from modular_monolith.common.domain import Error, ValidationError, utc_now

T = TypeVar("T")

_EMAIL_RE = re.compile(r"^[^@\s]+@[^@\s]+\.[^@\s]+$")
_TRACEPARENT_RE = re.compile(r"^[0-9a-f]{2}-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$")


class AppException(RuntimeError):
    def __init__(self, operation: str, error: Error) -> None:
        super().__init__(f"Operation '{operation}' failed with '{error.code}': {error.description}")
        self.operation = operation
        self.error = error


class Clock(Protocol):
    def now_utc(self) -> datetime: ...


class SystemClock:
    def now_utc(self) -> datetime:
        return utc_now()


@dataclass(frozen=True)
class PagedList(Generic[T]):
    items: list[T]
    page: int
    page_size: int
    total_count: int

    @property
    def has_next_page(self) -> bool:
        return self.page * self.page_size < self.total_count

    @property
    def has_previous_page(self) -> bool:
        return self.page > 1


@dataclass(frozen=True)
class IntegrationEvent:
    id: UUID
    occurred_on_utc: datetime


outbox_delivery: ContextVar[bool] = ContextVar("outbox_delivery", default=False)


class EventBus(Protocol):
    async def publish(self, integration_event: IntegrationEvent) -> None: ...


@dataclass(frozen=True)
class TopicSubscriptionTelemetry:
    topic_name: str
    event_type_name: str
    subscription_name: str
    handler_type_name: str
    pending_messages: int
    delivered_count: int
    retried_count: int
    dead_lettered_count: int


@dataclass(frozen=True)
class DeadLetterItem:
    id: UUID
    event_id: UUID
    topic_name: str
    subscription_name: str
    error_message: str
    attempts: int
    failed_at_utc: datetime


@dataclass(frozen=True)
class EventBusDiagnosticsSnapshot:
    total_published: int
    total_delivered: int
    total_retried: int
    total_dead_lettered: int
    active_in_flight: int
    subscriptions: list[TopicSubscriptionTelemetry]
    dead_letters: list[DeadLetterItem]


class EventBusDiagnostics(Protocol):
    def get_snapshot(self) -> EventBusDiagnosticsSnapshot: ...
    async def replay_dead_letter(self, dead_letter_id: UUID) -> bool: ...
    async def wait_for_idle(self, timeout_seconds: float = 10.0) -> bool: ...


@dataclass(frozen=True)
class ExternalIdentityInfo:
    identity_id: str
    email: str
    first_name: str
    last_name: str


@dataclass(frozen=True)
class PermissionsResponse:
    user_id: UUID
    permissions: frozenset[str]


@dataclass(frozen=True)
class AuthContext:
    user_id: UUID
    identity_id: str
    email: str | None
    permissions: frozenset[str]


class CacheService(Protocol):
    async def get(self, key: str) -> Any | None: ...
    async def set(self, key: str, value: Any, ttl_seconds: int = 300) -> None: ...
    async def remove(self, key: str) -> None: ...


class DbQueryExecutor(Protocol):
    async def fetch_all(self, sql: str, params: Sequence[Any] = ()) -> list[dict[str, Any]]: ...
    async def fetch_one(self, sql: str, params: Sequence[Any] = ()) -> dict[str, Any] | None: ...
    async def fetch_val(self, sql: str, params: Sequence[Any] = ()) -> Any: ...


# W3C Distributed Tracing Context & Lightweight Span Sink
@dataclass(frozen=True)
class TraceContext:
    trace_id: str
    span_id: str
    trace_flags: str = "01"

    def to_traceparent(self) -> str:
        return f"00-{self.trace_id}-{self.span_id}-{self.trace_flags}"


@dataclass
class SpanRecord:
    trace_id: str
    span_id: str
    parent_span_id: str | None
    name: str
    kind: int  # OTLP SpanKind: 1=INTERNAL, 2=SERVER, 3=CLIENT, 4=PRODUCER, 5=CONSUMER
    start_time_unix_nano: int
    end_time_unix_nano: int
    attributes: dict[str, Any] = field(default_factory=dict)
    status_error: str | None = None


_CURRENT_TRACE: ContextVar[TraceContext | None] = ContextVar("modular_monolith_trace_context", default=None)
_SPAN_SINK: Callable[[SpanRecord], None] | None = None


def set_span_sink(sink: Callable[[SpanRecord], None] | None) -> None:
    global _SPAN_SINK
    _SPAN_SINK = sink


def parse_traceparent(raw: str | None) -> TraceContext | None:
    if not raw:
        return None
    match = _TRACEPARENT_RE.match(raw.strip().lower())
    if not match:
        return None
    trace_id, span_id, flags = match.groups()
    if trace_id == "0" * 32 or span_id == "0" * 16:
        return None
    return TraceContext(trace_id=trace_id, span_id=span_id, trace_flags=flags)


def current_trace_context() -> TraceContext | None:
    return _CURRENT_TRACE.get()


def current_traceparent() -> str | None:
    ctx = _CURRENT_TRACE.get()
    return ctx.to_traceparent() if ctx is not None else None


@contextmanager
def trace_span(
    name: str,
    kind: int = 1,
    parent_traceparent: str | None = None,
    attributes: dict[str, Any] | None = None,
) -> Iterator[TraceContext]:
    parent = parse_traceparent(parent_traceparent) if parent_traceparent else _CURRENT_TRACE.get()
    trace_id = parent.trace_id if parent else secrets.token_hex(16)
    parent_span_id = parent.span_id if parent else None
    flags = parent.trace_flags if parent else "01"
    span_id = secrets.token_hex(8)
    ctx = TraceContext(trace_id=trace_id, span_id=span_id, trace_flags=flags)

    token = _CURRENT_TRACE.set(ctx)
    start_ns = time.time_ns()
    err_msg: str | None = None
    try:
        yield ctx
    except Exception as exc:
        err_msg = str(exc)
        raise
    finally:
        end_ns = time.time_ns()
        _CURRENT_TRACE.reset(token)
        if _SPAN_SINK is not None:
            _SPAN_SINK(
                SpanRecord(
                    trace_id=trace_id,
                    span_id=span_id,
                    parent_span_id=parent_span_id,
                    name=name,
                    kind=kind,
                    start_time_unix_nano=start_ns,
                    end_time_unix_nano=max(start_ns + 1, end_ns),
                    attributes=dict(attributes) if attributes else {},
                    status_error=err_msg,
                )
            )


class Validator:
    def __init__(self) -> None:
        self._errors: list[Error] = []

    def add(self, code: str, description: str) -> Validator:
        self._errors.append(Error.validation(code, description))
        return self

    def not_empty(self, field_name: str, value: str | None) -> Validator:
        if value is None or not str(value).strip():
            self.add(f"{field_name}.NotEmpty", f"'{field_name}' must not be empty.")
        return self

    def max_length(self, field_name: str, value: str | None, limit: int) -> Validator:
        if value is not None and len(value) > limit:
            self.add(f"{field_name}.MaxLength", f"'{field_name}' must be at most {limit} characters.")
        return self

    def min_length(self, field_name: str, value: str | None, minimum: int) -> Validator:
        if value is None or len(value) < minimum:
            self.add(f"{field_name}.MinLength", f"'{field_name}' must be at least {minimum} characters.")
        return self

    def exact_length(self, field_name: str, value: str | None, length: int) -> Validator:
        if value is None or len(value.strip()) != length:
            self.add(f"{field_name}.Length", f"'{field_name}' must be exactly {length} characters.")
        return self

    def email(self, field_name: str, value: str | None) -> Validator:
        if value is not None and value.strip() and not _EMAIL_RE.match(value.strip()):
            self.add(f"{field_name}.InvalidEmail", f"'{field_name}' is not a valid email address.")
        return self

    def matches(self, field_name: str, value: str | None, pattern: re.Pattern[str]) -> Validator:
        if value is not None and value.strip() and not pattern.match(value.strip()):
            self.add(f"{field_name}.InvalidFormat", f"'{field_name}' has an invalid format.")
        return self

    def greater_than(
        self, field_name: str, value: int | float | Decimal, threshold: int | float | Decimal
    ) -> Validator:
        if value <= threshold:
            self.add(f"{field_name}.GreaterThan", f"'{field_name}' must be greater than {threshold}.")
        return self

    def greater_than_or_equal(
        self, field_name: str, value: int | float | Decimal, threshold: int | float | Decimal
    ) -> Validator:
        if value < threshold:
            self.add(f"{field_name}.GreaterThanOrEqual", f"'{field_name}' must be >= {threshold}.")
        return self

    def less_than_or_equal(
        self, field_name: str, value: int | float | Decimal, threshold: int | float | Decimal
    ) -> Validator:
        if value > threshold:
            self.add(f"{field_name}.LessThanOrEqual", f"'{field_name}' must be <= {threshold}.")
        return self

    def not_empty_uuid(self, field_name: str, value: UUID | None) -> Validator:
        if value is None or value.int == 0:
            self.add(f"{field_name}.NotEmpty", f"'{field_name}' must not be empty.")
        return self

    def not_empty_collection(self, field_name: str, items: Sequence[Any] | None) -> Validator:
        if not items:
            self.add(f"{field_name}.NotEmpty", f"'{field_name}' must contain at least one element.")
        return self

    def build_error(self) -> ValidationError | None:
        if not self._errors:
            return None
        return ValidationError.create(self._errors)
