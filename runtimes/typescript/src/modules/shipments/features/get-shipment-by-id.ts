import { type DbQueryExecutor } from "../../../common/database.js";
import { Result } from "../../../common/domain/index.js";
import { ShipmentErrors } from "../domain/index.js";
import {
  mapShipmentHead, SHIPMENT_COLUMNS, shipmentItemsJson, type ShipmentHeadSqlRow, type ShipmentResponse,
} from "./shipment-row.js";
import type { Hono } from "hono";
import { type AppHttpEnv, requirePermission, resultProblemResponse, uuidParam } from "../../../common/web/api-results.js";
import { SHIPMENTS_MANAGE_PERMISSION, SHIPMENTS_READ_PERMISSION } from "./permissions.js";

export interface GetShipmentByIdQuery {
  readonly customerId?: string | null;
  readonly shipmentId: string;
}

export class GetShipmentByIdQueryHandler {
  public constructor(
    private readonly db: DbQueryExecutor,
  ) {}

  public async handle(query: GetShipmentByIdQuery): Promise<Result<ShipmentResponse>> {
    const headSql = `
      SELECT ${SHIPMENT_COLUMNS}, ${shipmentItemsJson("s.id")} AS items
      FROM shipments.shipments s
      WHERE s.id = $1::uuid AND ($2::uuid IS NULL OR s.customer_id = $2)
    `;
    const headRows = await this.db.query<ShipmentHeadSqlRow>(headSql, [query.shipmentId, query.customerId ?? null]);
    const head = headRows[0];
    if (!head) {
      return Result.fail<ShipmentResponse>(ShipmentErrors.notFound(query.shipmentId));
    }

    return Result.ok(mapShipmentHead(head));
  }
}

export function registerGetShipmentByIdEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly getShipmentByIdHandler: GetShipmentByIdQueryHandler;
  },
): void {
  router.get("/api/shipments/:id", requirePermission(SHIPMENTS_READ_PERMISSION), uuidParam("id"), async (c) => {
    const id = c.req.param("id");
    const principal = c.get("principal");
    if (!principal) return c.body(null, 401);
    const customerId = principal.permissions.has(SHIPMENTS_MANAGE_PERMISSION) ? null : principal.userId;
    const result = await deps.getShipmentByIdHandler.handle({ customerId, shipmentId: id });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
