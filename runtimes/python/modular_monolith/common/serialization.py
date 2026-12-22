"""JSON wire format shared by the outbox, the inbox and the RabbitMQ transport: camelCase keys,
UUIDs and decimals as strings, ISO-8601 timestamps."""

from __future__ import annotations

import dataclasses
import types
import typing
from datetime import datetime
from decimal import Decimal
from enum import Enum
from functools import cache
from typing import Any, TypeVar
from uuid import UUID

T = TypeVar("T")


def _camel(name: str) -> str:
    first, *rest = name.split("_")
    return first + "".join(word.capitalize() for word in rest)


@cache
def _wire_fields(cls: type) -> tuple[tuple[str, str], ...]:
    """Each field of a dataclass with its camelCase key, worked out once per class."""
    return tuple((f.name, _camel(f.name)) for f in dataclasses.fields(cls))


def encode(value: Any) -> Any:
    """Turns an event dataclass (and nested contracts) into JSON-ready data with camelCase keys."""
    if dataclasses.is_dataclass(value) and not isinstance(value, type):
        return {key: encode(getattr(value, name)) for name, key in _wire_fields(type(value))}
    if isinstance(value, (list, tuple)):
        return [encode(item) for item in value]
    if isinstance(value, Enum):
        return value.value
    if isinstance(value, UUID | Decimal):
        return str(value)
    if isinstance(value, datetime):
        return value.isoformat()
    return value


@cache
def _hints(cls: type) -> dict[str, Any]:
    return typing.get_type_hints(cls)


def _decode(tp: Any, raw: Any) -> Any:
    origin = typing.get_origin(tp)
    if origin in (types.UnionType, typing.Union):
        if raw is None:
            return None
        inner = [a for a in typing.get_args(tp) if a is not type(None)]
        return _decode(inner[0], raw)
    if origin in (tuple, list):
        item_type = typing.get_args(tp)[0]
        items = [_decode(item_type, item) for item in raw]
        return tuple(items) if origin is tuple else items
    if dataclasses.is_dataclass(tp) and isinstance(tp, type):
        return decode(tp, raw)
    if isinstance(tp, type) and issubclass(tp, Enum):
        return tp(raw)
    if tp is UUID:
        return UUID(str(raw))
    if tp is Decimal:
        return Decimal(str(raw))
    if tp is datetime:
        return datetime.fromisoformat(str(raw))
    if tp in (int, str, bool, float):
        return tp(raw)
    return raw


def decode(cls: type[T], data: dict[str, Any]) -> T:
    """Rebuilds an event dataclass from data produced by `encode`."""
    hints = _hints(cls)
    kwargs: dict[str, Any] = {}
    for name, key in _wire_fields(cls):
        if key in data:
            kwargs[name] = _decode(hints[name], data[key])
    return cls(**kwargs)
