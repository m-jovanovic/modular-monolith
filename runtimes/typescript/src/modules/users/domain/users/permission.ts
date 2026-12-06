import type { RoleName } from "./role.js";

export const ALL_PERMISSIONS = [
  "users:read",
  "users:modify",
  "catalog:read",
  "catalog:modify",
  "inventory:read",
  "inventory:modify",
  "orders:read",
  "orders:create",
  "orders:manage",
  "shipments:read",
  "shipments:manage",
  "system:read",
  "system:manage",
] as const;

export const ROLE_PERMISSION_GRANTS: Readonly<Record<RoleName, readonly string[]>> = {
  Admin: [...ALL_PERMISSIONS],
  CatalogManager: [
    "users:read",
    "catalog:read",
    "catalog:modify",
    "inventory:read",
    "orders:read",
    "system:read",
  ],
  WarehouseOperator: [
    "users:read",
    "catalog:read",
    "inventory:read",
    "inventory:modify",
    "orders:read",
    "shipments:read",
    "shipments:manage",
    "system:read",
  ],
  Customer: [
    "users:read",
    "catalog:read",
    "inventory:read",
    "orders:read",
    "orders:create",
    "shipments:read",
  ],
};
