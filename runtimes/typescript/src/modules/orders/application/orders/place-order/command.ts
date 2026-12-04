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
