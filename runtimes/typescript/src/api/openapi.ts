export function buildOpenApiDocument(): Record<string, unknown> {
  const ok200 = { description: "OK" };
  const created201 = { description: "Created" };
  const noContent204 = { description: "No Content" };
  const problem400 = { description: "Bad Request (RFC 9457 ProblemDetails)" };
  const unauth401 = { description: "Unauthorized" };
  const forbidden403 = { description: "Forbidden" };
  const notFound404 = { description: "Not Found" };
  const conflict409 = { description: "Conflict" };

  const bearerSecurity = [{ Bearer: [] }];

  return {
    openapi: "3.1.0",
    info: {
      title: "Orbit Modular Monolith API",
      version: "1.0.0",
      description:
        "Orbit B2B Commerce & Fulfillment Modular Monolith — TypeScript (Node 24 + Hono + PostgreSQL 18 Schema-per-Module)",
    },
    tags: [
      { name: "System" },
      { name: "Users" },
      { name: "Catalog" },
      { name: "Inventory" },
      { name: "Orders" },
      { name: "Shipments" },
    ],
    components: {
      securitySchemes: {
        Bearer: {
          type: "http",
          scheme: "bearer",
          bearerFormat: "JWT",
        },
      },
    },
    paths: {
      "/health": {
        get: { tags: ["System"], summary: "Liveness probe", responses: { "200": ok200 } },
      },
      "/ready": {
        get: {
          tags: ["System"],
          summary: "Readiness probe across all 5 module schemas",
          responses: { "200": ok200 },
        },
      },
      "/api/system/architecture": {
        get: {
          tags: ["System"],
          summary: "Runtime, schema-per-module, OTel, and EventBus telemetry snapshot",
          responses: { "200": ok200 },
        },
      },
      "/api/system/demo-personas": {
        get: {
          tags: ["System"],
          summary: "List demo workspace personas",
          responses: { "200": ok200 },
        },
      },
      "/api/system/event-bus/dead-letters/{id}/replay": {
        post: {
          tags: ["System"],
          security: bearerSecurity,
          summary: "Replay a dead-lettered integration event",
          responses: { "204": noContent204, "401": unauth401, "403": forbidden403, "404": notFound404 },
        },
      },
      "/openapi/v1.json": {
        get: { tags: ["System"], summary: "OpenAPI 3.1 specification", responses: { "200": ok200 } },
      },
      "/api/users/register": {
        post: {
          tags: ["Users"],
          summary: "Register a new customer user",
          responses: { "201": created201, "400": problem400, "409": conflict409 },
        },
      },
      "/api/users/login": {
        post: {
          tags: ["Users"],
          summary: "Authenticate with local credentials and issue HS512 JWT",
          responses: { "200": ok200, "400": problem400 },
        },
      },
      "/api/users/me": {
        get: {
          tags: ["Users"],
          security: bearerSecurity,
          summary: "Get current authenticated user profile",
          responses: { "200": ok200, "401": unauth401, "403": forbidden403 },
        },
      },
      "/api/users": {
        get: {
          tags: ["Users"],
          security: bearerSecurity,
          summary: "List all users",
          responses: { "200": ok200, "401": unauth401, "403": forbidden403 },
        },
      },
      "/api/users/me/profile": {
        put: {
          tags: ["Users"],
          security: bearerSecurity,
          summary: "Update current user profile",
          responses: { "204": noContent204, "400": problem400, "401": unauth401 },
        },
      },
      "/api/users/{id}/role": {
        put: {
          tags: ["Users"],
          security: bearerSecurity,
          summary: "Assign a role to a user and evict permission cache",
          responses: { "204": noContent204, "400": problem400, "404": notFound404 },
        },
      },
      "/api/catalog/categories": {
        get: { tags: ["Catalog"], summary: "List catalog categories", responses: { "200": ok200 } },
        post: {
          tags: ["Catalog"],
          security: bearerSecurity,
          summary: "Create a catalog category",
          responses: { "201": created201, "400": problem400, "409": conflict409 },
        },
      },
      "/api/catalog/products": {
        get: { tags: ["Catalog"], summary: "Search paginated catalog products", responses: { "200": ok200 } },
        post: {
          tags: ["Catalog"],
          security: bearerSecurity,
          summary: "Create a product SKU",
          responses: { "201": created201, "400": problem400, "404": notFound404, "409": conflict409 },
        },
      },
      "/api/catalog/products/{id}": {
        get: {
          tags: ["Catalog"],
          summary: "Get product by ID",
          responses: { "200": ok200, "404": notFound404 },
        },
        put: {
          tags: ["Catalog"],
          security: bearerSecurity,
          summary: "Update product details",
          responses: { "204": noContent204, "400": problem400, "404": notFound404 },
        },
      },
      "/api/catalog/products/{id}/publish": {
        post: {
          tags: ["Catalog"],
          security: bearerSecurity,
          summary: "Publish draft product to Active",
          responses: { "204": noContent204, "400": problem400, "404": notFound404, "409": conflict409 },
        },
      },
      "/api/catalog/products/{id}/price": {
        put: {
          tags: ["Catalog"],
          security: bearerSecurity,
          summary: "Update product unit price",
          responses: { "204": noContent204, "400": problem400, "404": notFound404 },
        },
      },
      "/api/catalog/products/{id}/discontinue": {
        post: {
          tags: ["Catalog"],
          security: bearerSecurity,
          summary: "Discontinue product",
          responses: { "204": noContent204, "400": problem400, "404": notFound404 },
        },
      },
      "/api/inventory/stock": {
        get: { tags: ["Inventory"], summary: "List warehouse stock items", responses: { "200": ok200 } },
      },
      "/api/inventory/stock/{productId}": {
        get: {
          tags: ["Inventory"],
          summary: "Get warehouse stock item by product ID",
          responses: { "200": ok200, "404": notFound404 },
        },
      },
      "/api/inventory/stock/{productId}/restock": {
        post: {
          tags: ["Inventory"],
          security: bearerSecurity,
          summary: "Restock warehouse item",
          responses: { "204": noContent204, "400": problem400, "404": notFound404 },
        },
      },
      "/api/inventory/stock/{productId}/adjust": {
        put: {
          tags: ["Inventory"],
          security: bearerSecurity,
          summary: "Adjust stock quantity and reorder threshold",
          responses: { "204": noContent204, "400": problem400, "404": notFound404 },
        },
      },
      "/api/inventory/movements": {
        get: {
          tags: ["Inventory"],
          security: bearerSecurity,
          summary: "List stock ledger movements",
          responses: { "200": ok200, "401": unauth401, "403": forbidden403 },
        },
      },
      "/api/inventory/purchase-orders": {
        get: {
          tags: ["Inventory"], security: bearerSecurity, summary: "List supplier purchase orders",
          responses: { "200": ok200, "401": unauth401, "403": forbidden403 },
        },
        post: {
          tags: ["Inventory"], security: bearerSecurity, summary: "Order stock from a supplier",
          responses: { "201": created201, "400": problem400, "401": unauth401, "403": forbidden403, "404": notFound404, "409": conflict409 },
        },
      },
      "/api/inventory/purchase-orders/{id}/receive": {
        post: {
          tags: ["Inventory"], security: bearerSecurity, summary: "Receive stock against a supplier purchase order",
          responses: { "204": noContent204, "400": problem400, "401": unauth401, "403": forbidden403, "404": notFound404, "409": conflict409 },
        },
      },
      "/api/inventory/purchase-orders/{id}/cancel": {
        post: {
          tags: ["Inventory"], security: bearerSecurity, summary: "Cancel the remaining supplier order balance",
          responses: { "204": noContent204, "401": unauth401, "403": forbidden403, "404": notFound404, "409": conflict409 },
        },
      },
      "/api/orders": {
        post: {
          tags: ["Orders"],
          security: bearerSecurity,
          summary: "Place a purchase order",
          responses: { "201": created201, "400": problem400, "401": unauth401 },
        },
        get: {
          tags: ["Orders"],
          security: bearerSecurity,
          summary: "List paginated purchase orders",
          responses: { "200": ok200, "401": unauth401 },
        },
      },
      "/api/orders/overview": {
        get: {
          tags: ["Orders"],
          security: bearerSecurity,
          summary: "Get aggregate order status and revenue metrics",
          responses: { "200": ok200, "401": unauth401 },
        },
      },
      "/api/orders/{id}": {
        get: {
          tags: ["Orders"],
          security: bearerSecurity,
          summary: "Get purchase order by ID",
          responses: { "200": ok200, "404": notFound404 },
        },
      },
      "/api/orders/{id}/cancel": {
        post: {
          tags: ["Orders"],
          security: bearerSecurity,
          summary: "Cancel pending or confirmed order",
          responses: { "204": noContent204, "404": notFound404, "409": conflict409 },
        },
      },
      "/api/shipments": {
        get: {
          tags: ["Shipments"],
          security: bearerSecurity,
          summary: "List warehouse shipments",
          responses: { "200": ok200, "401": unauth401 },
        },
      },
      "/api/shipments/{id}": {
        get: {
          tags: ["Shipments"],
          security: bearerSecurity,
          summary: "Get shipment by ID",
          responses: { "200": ok200, "404": notFound404 },
        },
      },
      "/api/shipments/{id}/start-picking": {
        post: {
          tags: ["Shipments"],
          security: bearerSecurity,
          summary: "Start picking shipment",
          responses: { "204": noContent204, "404": notFound404, "409": conflict409 },
        },
      },
      "/api/shipments/{id}/pack": {
        post: {
          tags: ["Shipments"],
          security: bearerSecurity,
          summary: "Mark shipment packed",
          responses: { "204": noContent204, "404": notFound404, "409": conflict409 },
        },
      },
      "/api/shipments/{id}/dispatch": {
        post: {
          tags: ["Shipments"],
          security: bearerSecurity,
          summary: "Dispatch shipment with carrier and tracking code",
          responses: { "204": noContent204, "400": problem400, "404": notFound404, "409": conflict409 },
        },
      },
      "/api/shipments/{id}/deliver": {
        post: {
          tags: ["Shipments"],
          security: bearerSecurity,
          summary: "Confirm shipment delivery",
          responses: { "204": noContent204, "404": notFound404, "409": conflict409 },
        },
      },
    },
  };
}
