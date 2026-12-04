export interface CancelOrderCommand {
  readonly orderId: string;
  readonly customerId?: string | null;
  readonly reason: string;
}
