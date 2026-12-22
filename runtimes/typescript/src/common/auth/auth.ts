import type { Result } from "../domain/index.js";

export interface ExternalIdentityInfo {
  readonly identityId: string;
  readonly email: string;
  readonly firstName: string;
  readonly lastName: string;
  /** Asks for the Admin role while there is no administrator. */
  readonly firstAdmin?: boolean;
}

export interface PermissionsResponse {
  readonly userId: string;
  readonly email: string;
  readonly permissions: ReadonlySet<string>;
}

/** The seam the Users module implements so the auth middleware can resolve RBAC permissions. */
export interface IPermissionService {
  getUserPermissions(identityId: string): Promise<Result<PermissionsResponse>>;
  /** Tells whether any active user has the Admin role. */
  adminExists(): Promise<boolean>;
  getOrProvisionExternalUser(externalIdentity: ExternalIdentityInfo): Promise<Result<PermissionsResponse>>;
}

export interface AuthenticatedPrincipal {
  readonly userId: string;
  readonly identityId: string;
  readonly email: string | null;
  readonly permissions: ReadonlySet<string>;
}
