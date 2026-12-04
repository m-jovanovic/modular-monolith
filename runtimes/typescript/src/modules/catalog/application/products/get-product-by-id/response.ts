export interface ProductResponse {
  readonly id: string;
  readonly categoryId: string;
  readonly categoryName: string;
  readonly sku: string;
  readonly name: string;
  readonly description: string;
  readonly unitPrice: number;
  readonly currency: string;
  readonly weightGrams: number;
  readonly initialStockQuantity: number;
  readonly reorderThreshold: number;
  readonly status: string;
  readonly createdAtUtc: string;
  readonly updatedAtUtc: string;
}
