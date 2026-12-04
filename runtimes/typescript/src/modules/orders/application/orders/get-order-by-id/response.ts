export interface OrderItemResponse {
  readonly id: string;
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly quantity: number;
  readonly unitPrice: number;
  readonly lineTotal: number;
}

export interface OrderResponse {
  readonly id: string;
  readonly orderNumber: string;
  readonly customerId: string;
  readonly customerName: string;
  readonly customerEmail: string;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  readonly currency: string;
  readonly totalAmount: number;
  readonly status: string;
  readonly carrier: string | null;
  readonly trackingCode: string | null;
  readonly rejectionReason: string | null;
  readonly cancellationReason: string | null;
  readonly createdAtUtc: string;
  readonly updatedAtUtc: string;
  readonly items: readonly OrderItemResponse[];
}
