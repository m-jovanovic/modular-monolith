export interface GetOrderByIdQuery {
  readonly orderId: string;
  readonly customerId?: string | null;
}
