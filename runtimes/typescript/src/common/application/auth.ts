import type { Result } from "../domain/index.js";

export interface ExternalIdentityInfo {
  readonly identityId: string;
  readonly email: string;
  readonly firstName: string;
  readonly lastName: string;
}

export interface PermissionsResponse {
  readonly userId: string;
  readonly permissions: ReadonlySet<string>;
}

export interface IPermissionService {
  getUserPermissions(identityId: string): Promise<Result<PermissionsResponse>>;
  getOrProvisionExternalUser(externalIdentity: ExternalIdentityInfo): Promise<Result<PermissionsResponse>>;
}

export interface PasswordHasher {
  hash(password: string): Promise<string>;
  verify(password: string, passwordHash: string): Promise<boolean>;
}

export interface JwtProvider {
  createToken(
    userId: string,
    identityId: string,
    email: string,
    roles: readonly string[],
  ): Promise<string>;
}

export interface AuthenticatedPrincipal {
  readonly userId: string;
  readonly identityId: string;
  readonly email: string | null;
  readonly permissions: ReadonlySet<string>;
}
