import type {
  CommandHandler,
  ExternalIdentityInfo,
  IPermissionService,
  PermissionsResponse,
  QueryHandler,
} from "../../../../common/application/index.js";
import { Result } from "../../../../common/domain/index.js";
import type {
  GetUserPermissionsQuery,
  ProvisionExternalUserCommand,
} from "../../application/index.js";

export function createPermissionService(deps: {
  getUserPermissionsHandler: QueryHandler<GetUserPermissionsQuery, PermissionsResponse>;
  provisionExternalUserHandler: CommandHandler<ProvisionExternalUserCommand, string>;
}): IPermissionService {
  return {
    async getUserPermissions(identityId: string): Promise<Result<PermissionsResponse>> {
      return deps.getUserPermissionsHandler.handle({ identityId });
    },
    async getOrProvisionExternalUser(
      externalIdentity: ExternalIdentityInfo,
    ): Promise<Result<PermissionsResponse>> {
      const provisioned = await deps.provisionExternalUserHandler.handle({
        identityId: externalIdentity.identityId,
        email: externalIdentity.email,
        firstName: externalIdentity.firstName,
        lastName: externalIdentity.lastName,
      });
      if (provisioned.isFailure) {
        return Result.fail<PermissionsResponse>(provisioned.error);
      }
      return deps.getUserPermissionsHandler.handle({ identityId: externalIdentity.identityId });
    },
  };
}
