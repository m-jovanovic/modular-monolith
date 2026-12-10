import { type PgPool, type SchemaTransactionContext, runInSchemaTransaction } from "../../../common/database.js";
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
  if (!first) {
    return null;
  }
  const roles: Role[] = [];
  for (const r of rows) {
    if (r.role_name) {
      const parsed = Role.fromName(r.role_name);
      if (parsed && !roles.some((x) => x.name === parsed.name)) {
        roles.push(parsed);
      }
    }
  }
  return User.rehydrate({
    id: first.id,
    email: first.email,
    firstName: first.first_name,
    lastName: first.last_name,
    passwordHash: first.password_hash,
    identityId: first.identity_id,
    isActive: Boolean(first.is_active),
    createdAtUtc: new Date(first.created_at_utc),
    roles,
  });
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
}

/** Reads and writes for one open `users` schema transaction. */
export class UsersTransaction {
  private readonly schemaName = USERS_SCHEMA;

  public constructor(
    private readonly tx: SchemaTransactionContext,
    private readonly wakeupSignal: OutboxWakeupSignal,
  ) {}

  public async getUser(id: string): Promise<User | null> {
    const res = await this.tx.client.query<UserDbRow>(
      `SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc, ur.role_name
       FROM users.users u
       LEFT JOIN users.user_roles ur ON ur.user_id = u.id
       WHERE u.id = $1::uuid
       FOR UPDATE OF u`,
      [id],
    );
    return hydrateUserFromRows(res.rows);
  }

  public async getUserByIdentityId(identityId: string): Promise<User | null> {
    const res = await this.tx.client.query<UserDbRow>(
      `SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc, ur.role_name
       FROM users.users u
       LEFT JOIN users.user_roles ur ON ur.user_id = u.id
       WHERE u.identity_id = $1`,
      [identityId],
    );
    return hydrateUserFromRows(res.rows);
  }

  public async getUserByEmail(email: string): Promise<User | null> {
    const res = await this.tx.client.query<UserDbRow>(USER_BY_EMAIL_SQL, [email]);
    return hydrateUserFromRows(res.rows);
  }

  public async userExistsByEmail(email: string): Promise<boolean> {
    const res = await this.tx.client.query(
      "SELECT 1 FROM users.users WHERE email = $1 LIMIT 1",
      [email],
    );
    return Boolean(res.rowCount && res.rowCount > 0);
  }

  public async insertUser(user: User): Promise<void> {
    const activeTx = this.tx;

    await activeTx.client.query(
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

    for (const role of user.roles) {
      await activeTx.client.query(
        "INSERT INTO users.user_roles (user_id, role_name) VALUES ($1, $2)",
        [user.id, role.name],
      );
    }

    await insertOutboxMessages(activeTx, this.schemaName, [user], this.wakeupSignal);
  }

  public async updateUser(user: User): Promise<void> {
    const activeTx = this.tx;

    await activeTx.client.query(
      `UPDATE users.users
       SET email = $2,
           first_name = $3,
           last_name = $4,
           password_hash = $5,
           identity_id = $6,
           is_active = $7
       WHERE id = $1::uuid`,
      [
        user.id,
        user.email,
        user.firstName,
        user.lastName,
        user.passwordHash,
        user.identityId,
        user.isActive,
      ],
    );

    await activeTx.client.query("DELETE FROM users.user_roles WHERE user_id = $1::uuid", [user.id]);
    for (const role of user.roles) {
      await activeTx.client.query(
        "INSERT INTO users.user_roles (user_id, role_name) VALUES ($1, $2)",
        [user.id, role.name],
      );
    }

    await insertOutboxMessages(activeTx, this.schemaName, [user], this.wakeupSignal);
  }
}
