export interface MarkOrderShippedCommand {
  readonly orderId: string;
  readonly carrier: string;
  readonly trackingCode: string;
}
