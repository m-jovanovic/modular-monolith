export interface RejectOrderStockCommand {
  readonly orderId: string;
  readonly reason: string;
}
