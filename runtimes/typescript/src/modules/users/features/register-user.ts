import { GetUserQueryHandler } from "./get-user.js";
import { UsersDb } from "../database/users-db.js";
import { type Clock, type DomainEventHandler, isValidEmail, AppError } from "../../../common/kernel.js";
import { type IEventBus } from "../../../common/event-bus/events.js";
import { type Argon2idPasswordHasher } from "../../../common/auth/crypto.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { Role, User, UserErrors, type UserRegisteredDomainEvent } from "../domain/index.js";
import { createUserRegisteredIntegrationEvent } from "../contracts/user-registered-integration-event.js";

import type { Hono } from "hono";
import { type AppHttpEnv, parseJsonBody, problemResponse, resultProblemResponse } from "../../../common/web/api-results.js";

export interface RegisterUserCommand {
  readonly email: string;
  readonly password: string;
  readonly firstName: string;
  readonly lastName: string;
}

export function validateRegisterUser(cmd: RegisterUserCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (!isValidEmail(cmd.email) || cmd.email.trim().length > 256) {
    errors.push(Errors.validationItem("Email.Invalid", "A valid email address (max 256 chars) is required."));
  }
  if (typeof cmd.password !== "string" || cmd.password.length < 8 || cmd.password.length > 128) {
    errors.push(
      Errors.validationItem("Password.Invalid", "Password must be between 8 and 128 characters."),
    );
  }
  if (typeof cmd.firstName !== "string" || cmd.firstName.trim().length === 0 || cmd.firstName.length > 100) {
    errors.push(
      Errors.validationItem("FirstName.Invalid", "First name is required and must be <= 100 characters."),
    );
  }
  if (typeof cmd.lastName !== "string" || cmd.lastName.trim().length === 0 || cmd.lastName.length > 100) {
    errors.push(
      Errors.validationItem("LastName.Invalid", "Last name is required and must be <= 100 characters."),
    );
  }
  return errors;
}

export class RegisterUserCommandHandler {
  public constructor(
    private readonly deps: {
  db: UsersDb;
  passwordHasher: Argon2idPasswordHasher;
  clock: Clock;
},
  ) {}

  /** Public self-registration: always a Customer. */
  public handle(command: RegisterUserCommand): Promise<Result<string>> {
    return this.handleWithRole(command, Role.Customer);
  }

  /** Seeder-only path that registers an account with a given role. Never mapped to HTTP. */
  public async handleWithRole(command: RegisterUserCommand, targetRole: Role): Promise<Result<string>> {
    const failures = validateRegisterUser(command);
    if (failures.length > 0) {
      return Result.fail<string>(Errors.validation(failures));
    }

    const normalizedEmail = command.email.trim().toLowerCase();
    const passwordHash = await this.deps.passwordHasher.hash(command.password);
    return this.deps.db.runInTransaction(async (tx) => {
      if (await tx.userExistsByEmail(normalizedEmail)) {
        return Result.fail<string>(UserErrors.emailAlreadyInUse);
      }

      const createResult = User.create({
        email: normalizedEmail,
        firstName: command.firstName,
        lastName: command.lastName,
        passwordHash,
        initialRole: targetRole,
        createdAtUtc: this.deps.clock(),
      });

      if (createResult.isFailure) {
        return Result.fail<string>(createResult.error);
      }

      await tx.insertUser(createResult.value);
      return Result.ok(createResult.value.id);
    });
  }
}

export function createUserRegisteredDomainEventHandler(deps: {
  getUserHandler: GetUserQueryHandler;
  eventBus: IEventBus;
}): DomainEventHandler<UserRegisteredDomainEvent> {
  return {
    handlerName: "Users.UserRegisteredDomainEventHandler",
    eventType: "Users.UserRegisteredDomainEvent",
    async handle(domainEvent: UserRegisteredDomainEvent): Promise<void> {
      const res = await deps.getUserHandler.handle({ userId: domainEvent.userId });
      if (res.isFailure) {
        throw new AppError("GetUserQuery", res.error);
      }

      await deps.eventBus.publish(
        createUserRegisteredIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          userId: res.value.id,
          email: res.value.email,
          firstName: res.value.firstName,
          lastName: res.value.lastName,
        }),
      );
    },
  };
}

export function registerRegisterUserEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly isOidcMode: boolean;
    readonly registerUserHandler: RegisterUserCommandHandler;
  },
): void {
  router.post("/api/users/register", async (c) => {
    if (deps.isOidcMode) {
      return problemResponse(c, UserErrors.localAuthDisabledRegister);
    }

    const bodyResult = await parseJsonBody<{
      email?: string;
      password?: string;
      firstName?: string;
      lastName?: string;
    }>(c);
    if (bodyResult.isFailure) {
      return resultProblemResponse(c, bodyResult);
    }

    const result = await deps.registerUserHandler.handle({
      email: bodyResult.value.email ?? "",
      password: bodyResult.value.password ?? "",
      firstName: bodyResult.value.firstName ?? "",
      lastName: bodyResult.value.lastName ?? "",
    });

    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }

    return c.json({ userId: result.value }, 201, {
      Location: `/api/users/${result.value}`,
    });
  });
}
