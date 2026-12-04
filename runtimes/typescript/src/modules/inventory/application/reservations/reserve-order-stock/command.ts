export interface ReserveOrderStockLine {
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly quantity: number;
}

export interface ReserveOrderStockCommand {
  readonly customerId?: string | null;
  readonly orderId: string;
  readonly orderNumber: string;
  readonly recipientName: string;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  readonly lines: readonly ReserveOrderStockLine[];
}
