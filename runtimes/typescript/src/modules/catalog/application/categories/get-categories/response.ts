export interface CategoryResponse {
  readonly id: string;
  readonly slug: string;
  readonly name: string;
  readonly description: string;
  readonly productCount: number;
  readonly createdAtUtc: string;
}
