export interface SearchProductsQuery {
  readonly searchTerm?: string | null;
  readonly categoryId?: string | null;
  readonly status?: string | null;
  readonly page?: number;
  readonly pageSize?: number;
}
