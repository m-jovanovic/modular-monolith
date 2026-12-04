export interface CancelOrderCommand {
  readonly orderId: string;
  readonly reason: string;
}
