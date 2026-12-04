export interface ShipmentItemResponse {
  readonly id: string;
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly quantity: number;
}

export interface ShipmentResponse {
  readonly id: string;
  readonly shipmentNumber: string;
  readonly orderId: string;
  readonly orderNumber: string;
  readonly recipientName: string;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  readonly status: string;
  readonly carrier: string | null;
  readonly trackingCode: string | null;
  readonly createdAtUtc: string;
  readonly dispatchedAtUtc: string | null;
  readonly deliveredAtUtc: string | null;
  readonly items: readonly ShipmentItemResponse[];
}
