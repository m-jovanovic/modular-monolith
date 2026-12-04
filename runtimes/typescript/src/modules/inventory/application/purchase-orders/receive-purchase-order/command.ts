export interface ReceivePurchaseOrderCommand {
  readonly id: string;
  readonly receiptReference: string;
  readonly quantity: number;
}
