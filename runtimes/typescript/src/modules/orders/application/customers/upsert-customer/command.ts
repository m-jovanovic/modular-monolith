export interface UpsertCustomerCommand {
  readonly customerId: string;
  readonly email: string;
  readonly firstName: string;
  readonly lastName: string;
}
