import { isUniqueViolation, type PgPool, type SchemaTransactionContext, runInSchemaTransaction } from "../../../common/database.js";
import { type OutboxWakeupSignal, insertOutboxMessages } from "../../../common/outbox/outbox.js";
import { Role, User } from "../domain/index.js";
import { USERS_SCHEMA } from "./schema.js";

interface UserDbRow {
  id: string;
  email: string;
  first_name: string;
  last_name: string;
  password_hash: string | null;
  identity_id: string;
  is_active: boolean;
  created_at_utc: Date | string;
  role_name: string | null;
}

function hydrateUserFromRows(rows: readonly UserDbRow[]): User | null {
  const first = rows[0];
  return first ? hydrateUser(first, rows.map((r) => r.role_name)) : null;
}

function hydrateUser(row: Omit<UserDbRow, "role_name">, roleNames: readonly (string | null)[]): User {
  const roles = roleNames.map((name) => (name ? Role.fromName(name) : null)).filter((role) => role !== null);
  return User.rehydrate({
    id: row.id,
    email: row.email,
    firstName: row.first_name,
    lastName: row.last_name,
    passwordHash: row.password_hash,
    identityId: row.identity_id,
    isActive: Boolean(row.is_active),
    createdAtUtc: new Date(row.created_at_utc),
    roles,
  });
}

/** True when `error` is a concurrent registration of the same email winning the unique index. */
export function isEmailConflict(error: unknown): boolean {
  return isUniqueViolation(error, "ix_users_email");
}

export function isIdentityConflict(error: unknown): boolean {
  return isUniqueViolation(error, "ix_users_identity_id");
}

const USER_BY_EMAIL_SQL = `SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc, ur.role_name
       FROM users.users u
       LEFT JOIN users.user_roles ur ON ur.user_id = u.id
       WHERE u.email = $1`;

/** The users module database: runs a unit of work inside one `users` schema transaction. */
export class UsersDb {
  public constructor(
    private readonly pool: PgPool,
    private readonly wakeupSignal: OutboxWakeupSignal,
  ) {}

  public async runInTransaction<T>(work: (tx: UsersTransaction) => Promise<T>): Promise<T> {
    return runInSchemaTransaction(this.pool, USERS_SCHEMA, (tx) => work(new UsersTransaction(tx, this.wakeupSignal)));
  }

  /** The account signing in. One read, so it runs without a transaction. */
  public async findUserByEmail(email: string): Promise<User | null> {
    const res = await this.pool.query<UserDbRow>(USER_BY_EMAIL_SQL, [email]);
    return hydrateUserFromRows(res.rows);
  }

  /** Tells whether any active user has the Admin role. */
  public async adminExists(): Promise<boolean> {
    const res = await this.pool.query(
      `SELECT 1
       FROM users.user_roles ur
       JOIN users.users u ON u.id = ur.user_id
       WHERE ur.role_name = $1 AND u.is_active = TRUE
       LIMIT 1`,
      [Role.Admin.name],
    );
    return Boolean(res.rowCount && res.rowCount > 0);
  }

  public async findUserIdByIdentity(identityId: string): Promise<string | null> {
    const result = await this.pool.query<{ id: string }>(
      "SELECT id FROM users.users WHERE identity_id = $1", [identityId],
    );
    return result.rows[0]?.id ?? null;
  }
}

/** Reads and writes for one open `users` schema transaction. */
export class UsersTransaction {
  public constructor(
    private readonly tx: SchemaTransactionContext,
    private readonly wakeupSignal: OutboxWakeupSignal,
  ) {}

  /**
   * Locks the user row alone, then reads its roles in a second statement, so a caller that waited on the lock
   * sees the roles committed by the transaction it waited for.
   */
  public async getUser(id: string): Promise<User | null> {
    const res = await this.tx.client.query<Omit<UserDbRow, "role_name">>(
      `SELECT id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc
       FROM users.users
       WHERE id = $1::uuid
       FOR UPDATE`,
      [id],
    );
    const row = res.rows[0];
    if (!row) {
      return null;
    }
    const roles = await this.tx.client.query<{ role_name: string }>(
      "SELECT role_name FROM users.user_roles WHERE user_id = $1::uuid",
      [id],
    );
    return hydrateUser(row, roles.rows.map((r) => r.role_name));
  }

  public async userExistsByEmail(email: string): Promise<boolean> {
    const res = await this.tx.client.query(
      "SELECT 1 FROM users.users WHERE email = $1 LIMIT 1",
      [email],
    );
    return Boolean(res.rowCount && res.rowCount > 0);
  }

  /**
   * Locks every active administrator until the transaction ends and tells whether one besides `userId` remains.
   * Call it before `getUser`: every caller then takes the row locks in the same order, and two administrators who
   * remove each other are handled one after the other.
   */
  public async lockOtherAdministrators(userId: string): Promise<boolean> {
    const res = await this.tx.client.query<{ id: string }>(
      `SELECT u.id
       FROM users.users u
       JOIN users.user_roles ur ON ur.user_id = u.id
       WHERE ur.role_name = $1 AND u.is_active = TRUE
       ORDER BY u.id
       FOR UPDATE`,
      [Role.Admin.name],
    );
    return res.rows.some((row) => row.id !== userId.toLowerCase());
  }

  public async insertUser(user: User): Promise<void> {
    await this.tx.client.query(
      `INSERT INTO users.users (id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc)
       VALUES ($1, $2, $3, $4, $5, $6, $7, $8)`,
      [
        user.id,
        user.email,
        user.firstName,
        user.lastName,
        user.passwordHash,
        user.identityId,
        user.isActive,
        user.createdAtUtc,
      ],
    );

    await this.insertRoles(user);

    await insertOutboxMessages(this.tx, USERS_SCHEMA, [user], this.wakeupSignal);
  }

  /** Under the user row lock, advance past any event that already used this millisecond.
   * Looking in the outbox includes undelivered changes made by other application instances. */
  public async nextProfileTime(user: User, now: Date): Promise<Date> {
    const floor = new Date(Math.max(user.createdAtUtc.getTime() + 1, now.getTime()));
    // Profile events use their occurrence time as the UUIDv7 prefix. Start the primary-key
    // scan at that millisecond so a profile edit does not scan the whole outbox.
    const firstId = floor.getTime().toString(16).padStart(12, "0").padEnd(32, "0");
    const { rows } = await this.tx.client.query<{ latest: Date | null }>(
      `SELECT max(occurred_on_utc) AS latest
       FROM users.outbox_messages
       WHERE id >= $3::uuid
         AND type = 'UserProfileUpdatedDomainEvent.v1'
         AND occurred_on_utc >= $2
         AND content->>'userId' = $1`,
      [user.id, floor, firstId],
    );
    const latest = rows[0]!.latest;
    return latest === null ? floor : new Date(latest.getTime() + 1);
  }

  /** Writes only the names and the profile event: a concurrent role change is never overwritten. */
  public async updateProfile(user: User): Promise<void> {
    await this.tx.client.query(
      "UPDATE users.users SET first_name = $2, last_name = $3 WHERE id = $1::uuid",
      [user.id, user.firstName, user.lastName],
    );

    await insertOutboxMessages(this.tx, USERS_SCHEMA, [user], this.wakeupSignal);
  }

  /** Writes only whether the user is active. */
  public async updateStatus(user: User): Promise<void> {
    await this.tx.client.query("UPDATE users.users SET is_active = $2 WHERE id = $1::uuid", [user.id, user.isActive]);
  }

  /** Rewrites only the user's roles; the user row itself is left untouched. */
  public async replaceRoles(user: User): Promise<void> {
    await this.tx.client.query("DELETE FROM users.user_roles WHERE user_id = $1::uuid", [user.id]);
    await this.insertRoles(user);
  }

  private async insertRoles(user: User): Promise<void> {
    await this.tx.client.query(
      "INSERT INTO users.user_roles (user_id, role_name) SELECT $1::uuid, unnest($2::varchar[])",
      [user.id, user.roles.map((role) => role.name)],
    );
  }
}
