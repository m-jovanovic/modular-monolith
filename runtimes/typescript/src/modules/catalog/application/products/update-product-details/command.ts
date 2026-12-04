export interface UpdateProductDetailsCommand {
  readonly productId: string;
  readonly name: string;
  readonly description: string;
  readonly weightGrams: number;
}
