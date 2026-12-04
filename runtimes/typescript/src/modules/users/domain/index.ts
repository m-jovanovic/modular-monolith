import { type DomainError, Entity, Errors, type IDomainEvent, Result, newUuid } from "../../../common/domain/index.js";

export type RoleName = "Admin" | "CatalogManager" | "WarehouseOperator" | "Customer";

export class Role {
  public static readonly Admin = new Role("Admin");
  public static readonly CatalogManager = new Role("CatalogManager");
  public static readonly WarehouseOperator = new Role("WarehouseOperator");
  public static readonly Customer = new Role("Customer");

  public readonly name: RoleName;

  private constructor(name: RoleName) {
    this.name = name;
  }

  public static fromName(name: string): Role | null {
    switch (name) {
      case "Admin":
        return Role.Admin;
      case "CatalogManager":
        return Role.CatalogManager;
      case "WarehouseOperator":
        return Role.WarehouseOperator;
      case "Customer":
        return Role.Customer;
      default:
        return null;
    }
  }
}

export const ALL_PERMISSIONS = [
  "users:read",
  "users:modify",
  "catalog:read",
  "catalog:modify",
  "inventory:read",
  "inventory:modify",
  "orders:read",
  "orders:create",
  "orders:manage",
  "shipments:read",
  "shipments:manage",
  "system:read",
] as const;

export const ROLE_PERMISSION_GRANTS: Readonly<Record<RoleName, readonly string[]>> = {
  Admin: [...ALL_PERMISSIONS],
  CatalogManager: [
    "users:read",
    "catalog:read",
    "catalog:modify",
    "inventory:read",
    "orders:read",
    "system:read",
  ],
  WarehouseOperator: [
    "users:read",
    "catalog:read",
    "inventory:read",
    "inventory:modify",
    "orders:read",
    "shipments:read",
    "shipments:manage",
    "system:read",
  ],
  Customer: [
    "users:read",
    "catalog:read",
    "inventory:read",
    "orders:read",
    "orders:create",
    "shipments:read",
  ],
};

export interface UserRegisteredDomainEvent extends IDomainEvent {
  readonly eventType: "Users.UserRegisteredDomainEvent";
  readonly userId: string;
}

export interface UserProfileUpdatedDomainEvent extends IDomainEvent {
  readonly eventType: "Users.UserProfileUpdatedDomainEvent";
  readonly userId: string;
  readonly firstName: string;
  readonly lastName: string;
}

export const UserErrors = {
  notFound(userId: string): DomainError {
    return Errors.notFound("Users.NotFound", `The user with identifier '${userId}' was not found.`);
  },
  emailAlreadyInUse: Errors.conflict(
    "Users.EmailAlreadyInUse",
    "The specified email address is already registered.",
  ),
  invalidCredentials: Errors.problem("Users.InvalidCredentials", "Invalid email or password."),
  deactivated: Errors.problem("Users.Deactivated", "This user account has been deactivated."),
  invalidRole(roleName: string): DomainError {
    return Errors.problem("Users.InvalidRole", `The role '${roleName}' is not recognized.`);
  },
  localAuthDisabledRegister: Errors.problem(
    "Users.LocalAuthDisabled",
    "Local password registration is disabled when Authentication:Mode is set to 'Oidc'. Authenticate via your configured Identity Provider.",
  ),
  localAuthDisabledLogin: Errors.problem(
    "Users.LocalAuthDisabled",
    "Local password login is disabled when Authentication:Mode is set to 'Oidc'. Obtain a bearer token from your configured Identity Provider.",
  ),
} as const;

export interface UserProps {
  readonly id: string;
  readonly email: string;
  firstName: string;
  lastName: string;
  passwordHash: string | null;
  identityId: string;
  isActive: boolean;
  readonly createdAtUtc: Date;
  roles: Role[];
}

export class User extends Entity {
  private readonly props: UserProps;

  private constructor(props: UserProps) {
    super();
    this.props = props;
  }

  public get id(): string {
    return this.props.id;
  }
  public get email(): string {
    return this.props.email;
  }
  public get firstName(): string {
    return this.props.firstName;
  }
  public get lastName(): string {
    return this.props.lastName;
  }
  public get passwordHash(): string | null {
    return this.props.passwordHash;
  }
  public get identityId(): string {
    return this.props.identityId;
  }
  public get isActive(): boolean {
    return this.props.isActive;
  }
  public get createdAtUtc(): Date {
    return this.props.createdAtUtc;
  }
  public get roles(): readonly Role[] {
    return this.props.roles;
  }

  public static create(params: {
    email: string;
    firstName: string;
    lastName: string;
    passwordHash: string;
    initialRole: Role;
    createdAtUtc: Date;
  }): Result<User> {
    if (!params.email || params.email.trim().length === 0) {
      return Result.fail<User>(Errors.problem("Users.InvalidEmail", "Email is required."));
    }

    const id = newUuid();
    const user = new User({
      id,
      email: params.email.trim().toLowerCase(),
      firstName: params.firstName.trim(),
      lastName: params.lastName.trim(),
      passwordHash: params.passwordHash,
      identityId: id,
      isActive: true,
      createdAtUtc: params.createdAtUtc,
      roles: [params.initialRole],
    });

    user.raise({
      id: newUuid(),
      eventType: "Users.UserRegisteredDomainEvent",
      occurredOnUtc: params.createdAtUtc,
      userId: user.id,
    } satisfies UserRegisteredDomainEvent);

    return Result.ok(user);
  }

  public static createFromExternalIdentity(params: {
    identityId: string;
    email: string;
    firstName: string;
    lastName: string;
    initialRole: Role;
    createdAtUtc: Date;
  }): Result<User> {
    if (!params.identityId || params.identityId.trim().length === 0) {
      return Result.fail<User>(
        Errors.problem("Users.InvalidIdentityId", "External identity subject is required."),
      );
    }
    if (!params.email || params.email.trim().length === 0) {
      return Result.fail<User>(Errors.problem("Users.InvalidEmail", "Email is required."));
    }

    const user = new User({
      id: newUuid(),
      email: params.email.trim().toLowerCase(),
      firstName: params.firstName.trim(),
      lastName: params.lastName.trim(),
      passwordHash: null,
      identityId: params.identityId.trim(),
      isActive: true,
      createdAtUtc: params.createdAtUtc,
      roles: [params.initialRole],
    });

    user.raise({
      id: newUuid(),
      eventType: "Users.UserRegisteredDomainEvent",
      occurredOnUtc: params.createdAtUtc,
      userId: user.id,
    } satisfies UserRegisteredDomainEvent);

    return Result.ok(user);
  }

  public static rehydrate(props: UserProps): User {
    return new User({
      ...props,
      roles: [...props.roles],
    });
  }

  public linkExternalIdentity(identityId: string): void {
    if (identityId && identityId.trim().length > 0) {
      this.props.identityId = identityId.trim();
    }
  }

  public updateProfile(firstName: string, lastName: string, occurredOnUtc: Date = new Date()): Result<void> {
    const trimmedFirst = firstName.trim();
    const trimmedLast = lastName.trim();

    if (this.props.firstName === trimmedFirst && this.props.lastName === trimmedLast) {
      return Result.ok();
    }

    this.props.firstName = trimmedFirst;
    this.props.lastName = trimmedLast;

    this.raise({
      id: newUuid(),
      eventType: "Users.UserProfileUpdatedDomainEvent",
      occurredOnUtc,
      userId: this.props.id,
      firstName: trimmedFirst,
      lastName: trimmedLast,
    } satisfies UserProfileUpdatedDomainEvent);

    return Result.ok();
  }

  public setSingleRole(role: Role): void {
    this.props.roles = [role];
  }

  public upgradePasswordHash(newPasswordHash: string): void {
    if (newPasswordHash.trim().length > 0) {
      this.props.passwordHash = newPasswordHash;
    }
  }

  public deactivate(): void {
    this.props.isActive = false;
  }

  public activate(): void {
    this.props.isActive = true;
  }
}

export interface UserRepository {
  getById(id: string): Promise<User | null>;
  getByIdentityId(identityId: string): Promise<User | null>;
  getByEmail(email: string): Promise<User | null>;
  existsByEmail(email: string): Promise<boolean>;
  insert(user: User): Promise<void>;
  update(user: User): Promise<void>;
}

export interface UsersUnitOfWork {
  runInTransaction<T>(work: (repo: UserRepository) => Promise<T>): Promise<T>;
}
