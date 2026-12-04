import {
  type CommandHandler,
  type JwtProvider,
  type PasswordHasher,
  type PermissionsResponse,
  type QueryHandler,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { UserErrors, type UserRepository, type UsersUnitOfWork } from "../../../domain/index.js";
import type { GetUserPermissionsQuery } from "../../users/get-user-permissions/index.js";
import type { LoginUserCommand } from "./command.js";
import type { AuthTokenResponse } from "./response.js";
import { validateLoginUser } from "./validator.js";

const DUMMY_ARGON2ID_HASH =
  "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$ZQGE5cINHkJEr8WLJJ+pZuuJIGyZXKzd6vwppSnqIYE";

export function createLoginUserCommandHandler(deps: {
  userRepository: UserRepository;
  unitOfWork?: UsersUnitOfWork;
  passwordHasher: PasswordHasher;
  jwtProvider: JwtProvider;
  getUserPermissionsHandler: QueryHandler<GetUserPermissionsQuery, PermissionsResponse>;
}): CommandHandler<LoginUserCommand, AuthTokenResponse> {
  return withValidation(validateLoginUser, {
    async handle(command: LoginUserCommand): Promise<Result<AuthTokenResponse>> {
      const normalizedEmail = command.email.trim().toLowerCase();
      const user = await deps.userRepository.getByEmail(normalizedEmail);

      if (!user || !user.passwordHash) {
        await deps.passwordHasher.verify(command.password, DUMMY_ARGON2ID_HASH);
        return Result.fail<AuthTokenResponse>(UserErrors.invalidCredentials);
      }

      if (!(await deps.passwordHasher.verify(command.password, user.passwordHash))) {
        return Result.fail<AuthTokenResponse>(UserErrors.invalidCredentials);
      }

      if (!user.isActive) {
        return Result.fail<AuthTokenResponse>(UserErrors.deactivated);
      }

      if (!user.passwordHash.startsWith("$argon2id$") && deps.unitOfWork) {
        const upgraded = await deps.passwordHasher.hash(command.password);
        await deps.unitOfWork.runInTransaction(async (repo) => {
          user.upgradePasswordHash(upgraded);
          await repo.update(user);
        });
      }

      const roles = user.roles.map((r) => r.name).sort();
      const accessToken = await deps.jwtProvider.createToken(
        user.id,
        user.identityId,
        user.email,
        roles,
      );

      const permRes = await deps.getUserPermissionsHandler.handle({ identityId: user.identityId });
      const permissions = permRes.isSuccess ? Array.from(permRes.value.permissions).sort() : [];

      return Result.ok({
        accessToken,
        userId: user.id,
        email: user.email,
        firstName: user.firstName,
        lastName: user.lastName,
        roles,
        permissions,
      });
    },
  });
}
