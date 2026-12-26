"""JSON wire format shared by the outbox, the inbox and the RabbitMQ transport: camelCase keys,
decimals as exact JSON numbers, UUIDs as strings, ISO-8601 timestamps."""

from __future__ import annotations

import dataclasses
import json
import re
import secrets
import types
import typing
from datetime import datetime
from decimal import Decimal
from enum import Enum
from functools import cache
from typing import Any, TypeVar
from uuid import UUID

T = TypeVar("T")


def camel(name: str) -> str:
    first, *rest = name.split("_")
    return first + "".join(word.capitalize() for word in rest)


@cache
def _wire_fields(cls: type) -> tuple[tuple[str, str], ...]:
    """Each field of a dataclass with its camelCase key, worked out once per class."""
    return tuple((f.name, camel(f.name)) for f in dataclasses.fields(cls))


def encode(value: Any) -> Any:
    """Turns an event dataclass (and nested contracts) into JSON-ready data with camelCase keys.
    Decimals stay as they are: write the result with `to_json`."""
    if dataclasses.is_dataclass(value) and not isinstance(value, type):
        return {key: encode(getattr(value, name)) for name, key in _wire_fields(type(value))}
    if isinstance(value, (list, tuple)):
        return [encode(item) for item in value]
    if isinstance(value, Enum):
        return value.value
    if isinstance(value, UUID):
        return str(value)
    if isinstance(value, datetime):
        return value.isoformat()
    return value


# A Decimal is first written as a string that carries this per-process token, then the quoted string is replaced by
# the bare number. Text can never forge the token: it is random, and json.dumps escapes the NUL it starts with.
_DECIMAL_TOKEN = f"\u0000{secrets.token_hex(8)}:"
_DECIMAL_PLACEHOLDER = re.compile('"' + re.escape(json.dumps(_DECIMAL_TOKEN)[1:-1]) + r'(-?[0-9]+(?:\.[0-9]+)?)"')


def _encode_decimal(value: object) -> str:
    if isinstance(value, Decimal) and value.is_finite():
        return _DECIMAL_TOKEN + format(value, "f")
    raise TypeError(f"Object of type {type(value).__name__} is not JSON serializable")


# One encoder for every call: json.dumps builds a new one each time when it is given any option.
_ENCODE_JSON = json.JSONEncoder(
    ensure_ascii=False, allow_nan=False, separators=(",", ":"), default=_encode_decimal
).encode


def to_json(value: Any) -> str:
    """JSON text with Decimal amounts as exact JSON numbers, never through a binary float."""
    return _DECIMAL_PLACEHOLDER.sub(r"\1", _ENCODE_JSON(value))


def from_json(text: str | bytes) -> Any:
    """Reads JSON with its fractional numbers as exact Decimals."""
    return json.loads(text, parse_float=Decimal)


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
