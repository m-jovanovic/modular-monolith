import type { Hono } from "hono";
import { type CommandHandler, isValidUuid } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  parseJsonBody,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { PlaceOrderCommand, PlaceOrderLineRequest } from "../../application/index.js";
import { ORDERS_CREATE_PERMISSION } from "../permissions.js";

export function registerPlaceOrderEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly placeOrderHandler: CommandHandler<PlaceOrderCommand, string>;
  },
): void {
  router.post("/api/orders", requirePermission(ORDERS_CREATE_PERMISSION), async (c) => {
    const principal = c.get("principal");
    if (!principal || !isValidUuid(principal.userId)) {
      return c.body(null, 401);
    }

    const bodyResult = await parseJsonBody<{
      recipientName?: string | null;
      shippingStreet?: string;
      shippingCity?: string;
      shippingCountry?: string;
      shippingPostalCode?: string;
      items?: Array<{ productId?: string; quantity?: number }>;
    }>(c);
    if (bodyResult.isFailure) {
      return resultProblemResponse(c, bodyResult);
    }

    const b = bodyResult.value;
    const lines: PlaceOrderLineRequest[] = Array.isArray(b.items)
      ? b.items.map((item) => ({
          productId: item?.productId ?? "",
          quantity: typeof item?.quantity === "number" ? item.quantity : Number(item?.quantity),
        }))
      : [];

    const result = await deps.placeOrderHandler.handle({
      customerId: principal.userId,
      fallbackEmail: principal.email,
      fallbackCustomerName: b.recipientName ?? null,
      shippingStreet: b.shippingStreet ?? "",
      shippingCity: b.shippingCity ?? "",
      shippingCountry: b.shippingCountry ?? "",
      shippingPostalCode: b.shippingPostalCode ?? "",
      items: lines,
    });

    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }

    return c.json({ orderId: result.value }, 201, {
      Location: `/api/orders/${result.value}`,
    });
  });
}
