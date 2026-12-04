export interface GetOrdersQuery {
  readonly customerId?: string | null;
  readonly status?: string | null;
  readonly page?: number;
  readonly pageSize?: number;
}
