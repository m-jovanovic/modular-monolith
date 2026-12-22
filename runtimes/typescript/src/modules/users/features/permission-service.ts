import { GetUserPermissionsQueryHandler } from "./get-user-permissions.js";
import { ProvisionExternalUserCommandHandler } from "./provision-external-user.js";
import type { UsersDb } from "../database/users-db.js";
import type { ExternalIdentityInfo, IPermissionService, PermissionsResponse } from "../../../common/auth/auth.js";
import { Result } from "../../../common/domain/index.js";



export function createPermissionService(deps: {
  getUserPermissionsHandler: GetUserPermissionsQueryHandler;
  provisionExternalUserHandler: ProvisionExternalUserCommandHandler;
  db: UsersDb;
}): IPermissionService {
  return {
    async getUserPermissions(identityId: string): Promise<Result<PermissionsResponse>> {
      return deps.getUserPermissionsHandler.handle({ identityId });
    },
    async adminExists(): Promise<boolean> {
      return deps.db.runInTransaction((tx) => tx.adminExists());
    },
    async getOrProvisionExternalUser(
      externalIdentity: ExternalIdentityInfo,
    ): Promise<Result<PermissionsResponse>> {
      const provisioned = await deps.provisionExternalUserHandler.handle({
        identityId: externalIdentity.identityId,
        email: externalIdentity.email,
        firstName: externalIdentity.firstName,
        lastName: externalIdentity.lastName,
        firstAdmin: externalIdentity.firstAdmin,
      });
      if (provisioned.isFailure) {
        return Result.fail<PermissionsResponse>(provisioned.error);
      }
      return deps.getUserPermissionsHandler.handle({ identityId: externalIdentity.identityId });
    },
  };
}
