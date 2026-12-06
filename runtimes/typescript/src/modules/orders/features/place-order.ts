import { OrdersDb } from "../database/orders-db.js";
import { type Clock, type DomainEventHandler, isValidUuid } from "../../../common/kernel.js";
import { type IEventBus } from "../../../common/event-bus/events.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import type { ICatalogPublicApi } from "../../catalog/contracts/index.js";
import { Customer, Order, OrderErrors, type OrderLineSnapshot, type OrderPlacedDomainEvent } from "../domain/index.js";
import { createOrderPlacedIntegrationEvent } from "../contracts/order-placed-integration-event.js";
import type { Hono } from "hono";
import { type AppHttpEnv, parseJsonBody, requirePermission, resultProblemResponse } from "../../../common/web/api-results.js";
import { ORDERS_CREATE_PERMISSION } from "./permissions.js";

export interface PlaceOrderLineRequest {
  readonly productId: string;
  readonly quantity: number;
}

export interface PlaceOrderCommand {
  readonly customerId: string;
  readonly fallbackEmail: string | null;
  readonly fallbackCustomerName: string | null;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  readonly items: readonly PlaceOrderLineRequest[];
}

export function validatePlaceOrder(cmd: PlaceOrderCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (cmd.fallbackCustomerName != null &&
      (typeof cmd.fallbackCustomerName !== "string" || [...cmd.fallbackCustomerName.trim()].length > 200)) {
    errors.push(Errors.validationItem("RecipientName.Invalid", "Recipient name must be at most 200 characters."));
  }
  if (!isValidUuid(cmd.customerId)) {
    errors.push(Errors.validationItem("CustomerId.Invalid", "Valid customerId is required."));
  }
  if (
    typeof cmd.shippingStreet !== "string" ||
    cmd.shippingStreet.trim().length === 0 ||
    cmd.shippingStreet.length > 250
  ) {
    errors.push(
      Errors.validationItem("ShippingStreet.Invalid", "Shipping street is required (max 250 chars)."),
    );
  }
  if (
    typeof cmd.shippingCity !== "string" ||
    cmd.shippingCity.trim().length === 0 ||
    cmd.shippingCity.length > 100
  ) {
    errors.push(
      Errors.validationItem("ShippingCity.Invalid", "Shipping city is required (max 100 chars)."),
    );
  }
  if (
    typeof cmd.shippingCountry !== "string" ||
    cmd.shippingCountry.trim().length === 0 ||
    cmd.shippingCountry.length > 100
  ) {
    errors.push(
      Errors.validationItem(
        "ShippingCountry.Invalid",
        "Shipping country is required (max 100 chars).",
      ),
    );
  }
  if (
    typeof cmd.shippingPostalCode !== "string" ||
    cmd.shippingPostalCode.trim().length === 0 ||
    cmd.shippingPostalCode.length > 30
  ) {
    errors.push(
      Errors.validationItem(
        "ShippingPostalCode.Invalid",
        "Shipping postal code is required (max 30 chars).",
      ),
    );
  }
  if (!Array.isArray(cmd.items) || cmd.items.length === 0) {
    errors.push(Errors.validationItem("Items.Empty", "At least one order line item is required."));
  } else {
    for (const line of cmd.items) {
      if (!line || !isValidUuid(line.productId)) {
        errors.push(
          Errors.validationItem("Items.ProductId.Invalid", "Each line item requires a valid productId."),
        );
      }
      if (
        !line ||
        typeof line.quantity !== "number" ||
        !Number.isInteger(line.quantity) ||
        line.quantity <= 0 ||
        line.quantity > 10_000
      ) {
        errors.push(
          Errors.validationItem(
            "Items.Quantity.Invalid",
            "Line item quantity must be an integer between 1 and 10000.",
          ),
        );
      }
    }
  }
  return errors;
}

export class PlaceOrderCommandHandler {
  public constructor(
    private readonly deps: {
  db: OrdersDb;
  catalogPublicApi: ICatalogPublicApi;
  clock: Clock;
},
  ) {}

  public async handle(command: PlaceOrderCommand): Promise<Result<string>> {
    const failures = validatePlaceOrder(command);
    if (failures.length > 0) {
      return Result.fail<string>(Errors.validation(failures));
    }

    const consolidatedMap = new Map<string, { productId: string; quantity: number }>();
    for (const item of command.items) {
      const key = item.productId.toLowerCase();
      const existing = consolidatedMap.get(key);
      if (existing) {
        consolidatedMap.set(key, {
          productId: existing.productId,
          quantity: existing.quantity + item.quantity,
        });
      } else {
        consolidatedMap.set(key, { productId: item.productId, quantity: item.quantity });
      }
    }
    const consolidatedLines = Array.from(consolidatedMap.values());
    const productIds = consolidatedLines.map((l) => l.productId);

    const activeProducts = await this.deps.catalogPublicApi.getActiveProductsByIds(productIds);

    const snapshots: OrderLineSnapshot[] = [];
    let orderCurrency: string | null = null;

    for (const requested of consolidatedLines) {
      const product = activeProducts.get(requested.productId.toLowerCase());
      if (!product) {
        return Result.fail<string>(OrderErrors.productUnavailable(requested.productId));
      }

      if (orderCurrency === null) {
        orderCurrency = product.currency;
      } else if (orderCurrency.toUpperCase() !== product.currency.toUpperCase()) {
        return Result.fail<string>(OrderErrors.mixedCurrenciesNotSupported);
      }

      snapshots.push({
        productId: product.productId,
        sku: product.sku,
        productName: product.name,
        quantity: requested.quantity,
        unitPrice: product.unitPrice,
      });
    }

    const utcNow = this.deps.clock();
    return this.deps.db.runInTransaction(async (tx) => {
      let customer = await tx.getCustomer(command.customerId);
      if (!customer) {
        if (!command.fallbackEmail || command.fallbackEmail.trim().length === 0) {
          return Result.fail<string>(OrderErrors.customerNotFound(command.customerId));
        }
        const fallbackName =
          command.fallbackCustomerName && command.fallbackCustomerName.trim().length > 0
            ? command.fallbackCustomerName.trim()
            : (command.fallbackEmail.split("@")[0] ?? "Customer");

        customer = Customer.create({
          id: command.customerId,
          email: command.fallbackEmail,
          firstName: fallbackName,
          lastName: "",
          createdAtUtc: utcNow,
        });
        await tx.insertCustomer(customer);
      }

      const createResult = Order.create({
        customerId: customer.id,
        customerName: customer.fullName,
        recipientName: command.fallbackCustomerName,
        customerEmail: customer.email,
        shippingStreet: command.shippingStreet,
        shippingCity: command.shippingCity,
        shippingCountry: command.shippingCountry,
        shippingPostalCode: command.shippingPostalCode,
        currency: orderCurrency ?? "USD",
        lineSnapshots: snapshots,
        utcNow,
      });

      if (createResult.isFailure) {
        return Result.fail<string>(createResult.error);
      }

      await tx.insertOrder(createResult.value);
      return Result.ok(createResult.value.id);
    });
  }
}

export function createOrderPlacedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<OrderPlacedDomainEvent> {
  return {
    handlerName: "Orders.OrderPlacedDomainEventHandler",
    eventType: "Orders.OrderPlacedDomainEvent",
    async handle(domainEvent: OrderPlacedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createOrderPlacedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          orderId: domainEvent.orderId,
          orderNumber: domainEvent.orderNumber,
          customerId: domainEvent.customerId,
          customerName: domainEvent.customerName,
          customerEmail: domainEvent.customerEmail,
          shippingStreet: domainEvent.shippingStreet,
          shippingCity: domainEvent.shippingCity,
          shippingCountry: domainEvent.shippingCountry,
          shippingPostalCode: domainEvent.shippingPostalCode,
          items: domainEvent.items.map((i) => ({
            productId: i.productId,
            sku: i.sku,
            productName: i.productName,
            quantity: i.quantity,
            unitPrice: i.unitPrice,
          })),
        }),
      );
    },
  };
}

export function registerPlaceOrderEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly placeOrderHandler: PlaceOrderCommandHandler;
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
