import { performance } from "node:perf_hooks";
import { Hono } from "hono";
import { type IEventBusDiagnostics, isValidUuid } from "../common/application/index.js";
import type { ModuleSchemaRegistry, OrbitConfig, PgPool } from "../common/infrastructure/index.js";
import { type OrbitHttpEnv, requirePermission } from "../common/presentation/index.js";
import { buildOpenApiDocument } from "./openapi.js";

export interface DemoPersonaDescriptor {
  readonly label: string;
  readonly role: string;
  readonly email: string;
  readonly password: string;
  readonly firstName: string;
  readonly lastName: string;
  readonly summary: string;
}

export const DEMO_PERSONAS: readonly DemoPersonaDescriptor[] = [
  {
    label: "Platform Admin",
    role: "Admin",
    email: "admin@orbit.io",
    password: "Orbit!Admin123",
    firstName: "Elena",
    lastName: "Vance",
    summary:
      "Full access across Users, Catalog, Inventory, Orders, Shipments, and System telemetry.",
  },
  {
    label: "Catalog Manager",
    role: "CatalogManager",
    email: "catalog@orbit.io",
    password: "Orbit!Catalog123",
    firstName: "Marcus",
    lastName: "Chen",
    summary: "Manages categories, SKUs, pricing, and product lifecycle transitions.",
  },
  {
    label: "Warehouse Operator",
    role: "WarehouseOperator",
    email: "warehouse@orbit.io",
    password: "Orbit!Warehouse123",
    firstName: "Sora",
    lastName: "Takahashi",
    summary:
      "Manages warehouse stock, restocks, picking, packing, carrier dispatch, and delivery.",
  },
  {
    label: "B2B Buyer",
    role: "Customer",
    email: "buyer@orbit.io",
    password: "Orbit!Buyer123",
    firstName: "Liam",
    lastName: "O'Connor",
    summary: "Browses active SKUs, submits purchase orders, and tracks or cancels orders.",
  },
];

const READINESS_SCHEMAS = ["users", "catalog", "inventory", "orders", "shipments"] as const;
const OTEL_SIGNALS = ["Traces", "Metrics", "Logs"] as const;

export function createSystemRouter(deps: {
  pool: PgPool;
  config: OrbitConfig;
  schemaRegistry: ModuleSchemaRegistry;
  eventBusDiagnostics: IEventBusDiagnostics;
}): Hono<OrbitHttpEnv> {
  const router = new Hono<OrbitHttpEnv>();
  const openApiDoc = buildOpenApiDocument();

  router.get("/health", (c) => {
    const start = performance.now();
    const durationMs = Math.round((performance.now() - start) * 100) / 100;
    return c.json(
      {
        status: "Healthy",
        totalDurationMs: durationMs,
        checks: [],
      },
      200,
    );
  });

  router.get("/ready", async (c) => {
    const totalStart = performance.now();
    const checks: Array<{
      name: string;
      status: "Healthy" | "Unhealthy";
      durationMs: number;
      error: string | null;
    }> = [];

    let allHealthy = true;

    for (const schemaName of READINESS_SCHEMAS) {
      const checkStart = performance.now();
      try {
        const res = await deps.pool.query<{ schema_name: string }>(
          "SELECT schema_name FROM information_schema.schemata WHERE schema_name = $1",
          [schemaName],
        );
        const durationMs = Math.round((performance.now() - checkStart) * 100) / 100;
        if (res.rows.length > 0) {
          checks.push({
            name: `schema:${schemaName}`,
            status: "Healthy",
            durationMs,
            error: null,
          });
        } else {
          allHealthy = false;
          checks.push({
            name: `schema:${schemaName}`,
            status: "Unhealthy",
            durationMs,
            error: `Schema '${schemaName}' does not exist.`,
          });
        }
      } catch (err) {
        allHealthy = false;
        const durationMs = Math.round((performance.now() - checkStart) * 100) / 100;
        checks.push({
          name: `schema:${schemaName}`,
          status: "Unhealthy",
          durationMs,
          error: err instanceof Error ? err.message : String(err),
        });
      }
    }

    const totalDurationMs = Math.round((performance.now() - totalStart) * 100) / 100;
    return c.json(
      {
        status: allHealthy ? "Healthy" : "Unhealthy",
        totalDurationMs,
        checks,
      },
      allHealthy ? 200 : 503,
    );
  });

  router.get("/api/system/architecture", (c) => {
    return c.json(
      {
        service: "Orbit Modular Monolith",
        runtime: "TypeScript (Node 24 + Hono)",
        databaseEngine: "PostgreSQL 18 (Schema-per-Module)",
        messagingTransport: "BoundedAsyncChannel Topic Pub/Sub + Transactional Outbox/Inbox",
        authentication: {
          mode: deps.config.authMode,
          authorizationModel: "In-App RBAC",
          oidcAuthority: deps.config.isOidcMode ? deps.config.oidc.authority || null : null,
        },
        openTelemetry: {
          otlpExporterEnabled: Boolean(deps.config.otel.otlpEndpoint),
          otlpEndpoint: deps.config.otel.otlpEndpoint,
          signals: OTEL_SIGNALS,
        },
        modules: deps.schemaRegistry.getModules(),
        eventBus: deps.eventBusDiagnostics.getSnapshot(),
      },
      200,
    );
  });

  router.get("/api/system/demo-personas", (c) => {
    return deps.config.seedDemoData ? c.json(DEMO_PERSONAS, 200) : c.notFound();
  });

  router.post(
    "/api/system/event-bus/dead-letters/:id/replay",
    requirePermission("system:read"),
    async (c) => {
      const id = c.req.param("id");
      if (!isValidUuid(id)) {
        return c.body(null, 404);
      }

      const replayed = await deps.eventBusDiagnostics.replayDeadLetter(id);
      return replayed ? c.body(null, 204) : c.body(null, 404);
    },
  );

  router.get("/openapi/v1.json", (c) => {
    return c.json(openApiDoc, 200);
  });

  return router;
}
