import { ShipmentsDb } from "../database/shipments-db.js";
import { Shipment, type ShipmentItemInput } from "../domain/index.js";
import { type Clock, type IIntegrationEventHandler, OrbitApplicationError } from "../../../common/application/index.js";
import { Result } from "../../../common/domain/index.js";
import type { OrderStockReservedIntegrationEvent } from "../../inventory/contracts/index.js";

export interface CreateShipmentForOrderCommand {
  readonly customerId?: string | null;
  readonly orderId: string;
  readonly orderNumber: string;
  readonly recipientName: string;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  readonly items: readonly ShipmentItemInput[];
}

export class CreateShipmentForOrderCommandHandler {
  public constructor(
    private readonly deps: {
  db: ShipmentsDb;
  clock: Clock;
},
  ) {}

  public async handle(command: CreateShipmentForOrderCommand): Promise<Result<string>> {
    return this.deps.db.runInTransaction(async (repo) => {
      await repo.lockOrder(command.orderId);
      const existing = await repo.getByOrderId(command.orderId);
      if (existing) {
        return Result.ok(existing.id);
      }

      const shipment = Shipment.create({
        orderId: command.orderId,
        orderNumber: command.orderNumber,
        recipientName: command.recipientName,
        shippingStreet: command.shippingStreet,
        shippingCity: command.shippingCity,
        shippingCountry: command.shippingCountry,
        shippingPostalCode: command.shippingPostalCode,
        items: command.items,
        utcNow: this.deps.clock.utcNow(),
      });

      if (await repo.isOrderCancelled(command.orderId)) shipment.cancelBeforeDispatch(this.deps.clock.utcNow());
      await repo.insert(shipment, command.customerId ?? null);
      return Result.ok(shipment.id);
    });
  }
}

export function createShipmentsOrderStockReservedIntegrationEventHandler(
  handler: CreateShipmentForOrderCommandHandler,
): IIntegrationEventHandler<OrderStockReservedIntegrationEvent> {
  return {
    handlerTypeName: "OrderStockReservedIntegrationEventHandler",
    async handle(integrationEvent: OrderStockReservedIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        customerId: integrationEvent.customerId ?? null,
          orderId: integrationEvent.orderId,
        orderNumber: integrationEvent.orderNumber,
        recipientName: integrationEvent.recipientName,
        shippingStreet: integrationEvent.shippingStreet,
        shippingCity: integrationEvent.shippingCity,
        shippingCountry: integrationEvent.shippingCountry,
        shippingPostalCode: integrationEvent.shippingPostalCode,
        items: integrationEvent.reservedItems.map((i) => ({
          productId: i.productId,
          sku: i.sku,
          productName: i.productName,
          quantity: i.quantity,
        })),
      });
      if (res.isFailure) {
        throw new OrbitApplicationError("CreateShipmentForOrderCommand", res.error);
      }
    },
  };
}
