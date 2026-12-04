export interface ProvisionExternalUserCommand {
  readonly identityId: string;
  readonly email: string;
  readonly firstName: string;
  readonly lastName: string;
}
