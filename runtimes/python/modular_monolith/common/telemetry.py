from __future__ import annotations

import asyncio
import json
import re
import secrets
import time
import urllib.request
from collections.abc import Callable, Iterator
from contextlib import contextmanager, suppress
from contextvars import ContextVar
from dataclasses import dataclass, field
from typing import Any

_TRACEPARENT_RE = re.compile(r"^[0-9a-f]{2}-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$")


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


class OtlpHttpSpanExporter:
    def __init__(self, service_name: str, endpoint: str | None) -> None:
        self._service_name = service_name
        self._traces_url: str | None = None
        if endpoint and endpoint.strip():
            base = endpoint.strip().rstrip("/")
            self._traces_url = base if base.endswith("/v1/traces") else f"{base}/v1/traces"
        self._queue: asyncio.Queue[SpanRecord] = asyncio.Queue(maxsize=2048)
        self._task: asyncio.Task[None] | None = None

    def enqueue(self, span: SpanRecord) -> None:
        if self._traces_url is None:
            return
        with suppress(asyncio.QueueFull):
            self._queue.put_nowait(span)

    async def start(self) -> None:
        if self._traces_url is None or self._task is not None:
            return
        set_span_sink(self.enqueue)
        self._task = asyncio.create_task(self._export_loop(), name="modular-monolith-otlp-exporter")

    async def stop(self) -> None:
        set_span_sink(None)
        if self._task is not None:
            self._task.cancel()
            await asyncio.gather(self._task, return_exceptions=True)
            self._task = None

    async def _export_loop(self) -> None:
        while True:
            first = await self._queue.get()
            batch = [first]
            while len(batch) < 64:
                try:
                    batch.append(self._queue.get_nowait())
                except asyncio.QueueEmpty:
                    break
            await self._flush_batch(batch)

    async def _flush_batch(self, spans: list[SpanRecord]) -> None:
        if not self._traces_url or not spans:
            return
        otlp_spans: list[dict[str, Any]] = []
        for s in spans:
            attrs: list[dict[str, Any]] = []
            for k, v in s.attributes.items():
                if isinstance(v, bool):
                    attrs.append({"key": k, "value": {"boolValue": v}})
                elif isinstance(v, int):
                    attrs.append({"key": k, "value": {"intValue": str(v)}})
                else:
                    attrs.append({"key": k, "value": {"stringValue": str(v)}})
            item: dict[str, Any] = {
                "traceId": s.trace_id,
                "spanId": s.span_id,
                "name": s.name,
                "kind": s.kind,
                "startTimeUnixNano": str(s.start_time_unix_nano),
                "endTimeUnixNano": str(s.end_time_unix_nano),
                "attributes": attrs,
                "status": {"code": 2, "message": s.status_error} if s.status_error else {"code": 1},
            }
            if s.parent_span_id:
                item["parentSpanId"] = s.parent_span_id
            otlp_spans.append(item)

        payload = {
            "resourceSpans": [
                {
                    "resource": {
                        "attributes": [
                            {"key": "service.name", "value": {"stringValue": self._service_name}},
                            {"key": "telemetry.sdk.language", "value": {"stringValue": "python"}},
                        ]
                    },
                    "scopeSpans": [{"scope": {"name": "modular_monolith.python"}, "spans": otlp_spans}],
                }
            ]
        }
        body = json.dumps(payload).encode("utf-8")
        url = self._traces_url

        def _post() -> None:
            req = urllib.request.Request(
                url,
                data=body,
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=2.0):
                pass

        with suppress(Exception):
            await asyncio.to_thread(_post)
