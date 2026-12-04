import type { ShipmentItemInput } from "../../../domain/index.js";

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
