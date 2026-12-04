import {
  type OutboxWakeupSignal,
  type PgPool,
  type PgPoolClient,
  type SchemaTransactionContext,
  getActiveSchemaTransaction,
  insertOutboxMessages,
  runInSchemaTransaction,
} from "../../../../common/infrastructure/index.js";
import { Role, User, type UserRepository, type UsersUnitOfWork } from "../../domain/index.js";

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

export class PgUserRepository implements UserRepository {
  private readonly pool: PgPool;
  private readonly schemaName: string;
  private readonly tx: SchemaTransactionContext | null;
  private readonly wakeupSignal: OutboxWakeupSignal;

  public constructor(
    pool: PgPool,
    schemaName: string,
    wakeupSignal: OutboxWakeupSignal,
    tx: SchemaTransactionContext | null = null,
  ) {
    this.pool = pool;
    this.schemaName = schemaName;
    this.wakeupSignal = wakeupSignal;
    this.tx = tx;
  }

  private get queryRunner(): PgPool | PgPoolClient {
    return this.tx?.client ?? getActiveSchemaTransaction(this.schemaName)?.client ?? this.pool;
  }

  public async getById(id: string): Promise<User | null> {
    const res = await this.queryRunner.query<UserDbRow>(
      `SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc, ur.role_name
       FROM users.users u
       LEFT JOIN users.user_roles ur ON ur.user_id = u.id
       WHERE u.id = $1::uuid`,
      [id],
    );
    return hydrateUserFromRows(res.rows);
  }

  public async getByIdentityId(identityId: string): Promise<User | null> {
    const res = await this.queryRunner.query<UserDbRow>(
      `SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc, ur.role_name
       FROM users.users u
       LEFT JOIN users.user_roles ur ON ur.user_id = u.id
       WHERE u.identity_id = $1`,
      [identityId],
    );
    return hydrateUserFromRows(res.rows);
  }

  public async getByEmail(email: string): Promise<User | null> {
    const res = await this.queryRunner.query<UserDbRow>(
      `SELECT u.id, u.email, u.first_name, u.last_name, u.password_hash, u.identity_id, u.is_active, u.created_at_utc, ur.role_name
       FROM users.users u
       LEFT JOIN users.user_roles ur ON ur.user_id = u.id
       WHERE u.email = $1`,
      [email],
    );
    return hydrateUserFromRows(res.rows);
  }

  public async existsByEmail(email: string): Promise<boolean> {
    const res = await this.queryRunner.query(
      "SELECT 1 FROM users.users WHERE email = $1 LIMIT 1",
      [email],
    );
    return Boolean(res.rowCount && res.rowCount > 0);
  }

  public async insert(user: User): Promise<void> {
    const activeTx = this.tx ?? getActiveSchemaTransaction(this.schemaName);
    if (!activeTx) {
      throw new Error("UserRepository.insert must run within UsersUnitOfWork transaction.");
    }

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

  public async update(user: User): Promise<void> {
    const activeTx = this.tx ?? getActiveSchemaTransaction(this.schemaName);
    if (!activeTx) {
      throw new Error("UserRepository.update must run within UsersUnitOfWork transaction.");
    }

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

export function createUsersUnitOfWork(
  pool: PgPool,
  schemaName: string,
  wakeupSignal: OutboxWakeupSignal,
): UsersUnitOfWork {
  return {
    async runInTransaction<T>(work: (repo: UserRepository) => Promise<T>): Promise<T> {
      return runInSchemaTransaction(pool, schemaName, async (tx) => {
        const repo = new PgUserRepository(pool, schemaName, wakeupSignal, tx);
        return work(repo);
      });
    },
  };
}
