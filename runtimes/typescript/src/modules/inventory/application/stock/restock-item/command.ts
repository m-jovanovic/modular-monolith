export interface RestockItemCommand {
  readonly productId: string;
  readonly quantity: number;
  readonly reference: string;
}
