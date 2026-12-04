export interface CreateProductCommand {
  readonly categoryId: string;
  readonly sku: string;
  readonly name: string;
  readonly description: string;
  readonly unitPrice: number;
  readonly currency: string;
  readonly weightGrams: number;
  readonly initialStockQuantity: number;
  readonly reorderThreshold: number;
  readonly publishImmediately: boolean;
}
