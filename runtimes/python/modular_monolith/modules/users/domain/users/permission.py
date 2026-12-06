from __future__ import annotations

from typing import ClassVar


class Permission:
    GET_USER = "users:read"
    MODIFY_USER = "users:modify"
    READ_CATALOG = "catalog:read"
    MODIFY_CATALOG = "catalog:modify"
    READ_INVENTORY = "inventory:read"
    MODIFY_INVENTORY = "inventory:modify"
    READ_ORDERS = "orders:read"
    CREATE_ORDERS = "orders:create"
    MANAGE_ORDERS = "orders:manage"
    READ_SHIPMENTS = "shipments:read"
    MANAGE_SHIPMENTS = "shipments:manage"
    READ_SYSTEM = "system:read"
    MANAGE_SYSTEM = "system:manage"

    ALL: ClassVar[tuple[str, ...]] = (
        GET_USER,
        MODIFY_USER,
        READ_CATALOG,
        MODIFY_CATALOG,
        READ_INVENTORY,
        MODIFY_INVENTORY,
        READ_ORDERS,
        CREATE_ORDERS,
        MANAGE_ORDERS,
        READ_SHIPMENTS,
        MANAGE_SHIPMENTS,
        READ_SYSTEM,
        MANAGE_SYSTEM,
    )
