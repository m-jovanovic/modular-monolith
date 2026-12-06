import { applyModuleSchemaMigration } from "../../../common/migration.js";
import { type PgPool, type PgPoolClient } from "../../../common/database.js";
import { ALL_PERMISSIONS, ROLE_PERMISSION_GRANTS, type RoleName } from "../domain/index.js";
import { USERS_SCHEMA } from "./schema.js";

const USERS_DOMAIN_DDL = `
CREATE TABLE IF NOT EXISTS users.permissions (
    code varchar(100) PRIMARY KEY
);

CREATE TABLE IF NOT EXISTS users.roles (
    name varchar(50) PRIMARY KEY
);

CREATE TABLE IF NOT EXISTS users.role_permissions (
    role_name varchar(50) NOT NULL REFERENCES users.roles(name) ON DELETE CASCADE,
    permission_code varchar(100) NOT NULL REFERENCES users.permissions(code) ON DELETE CASCADE,
    PRIMARY KEY (role_name, permission_code)
);
CREATE INDEX IF NOT EXISTS ix_role_permissions_permission_code ON users.role_permissions (permission_code);

CREATE TABLE IF NOT EXISTS users.users (
    id uuid PRIMARY KEY,
    email varchar(256) NOT NULL,
    first_name varchar(100) NOT NULL,
    last_name varchar(100) NOT NULL,
    password_hash varchar(512) NULL,
    identity_id varchar(128) NOT NULL,
    is_active boolean NOT NULL,
    created_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_users_email ON users.users (email);
CREATE UNIQUE INDEX IF NOT EXISTS ix_users_identity_id ON users.users (identity_id);

CREATE TABLE IF NOT EXISTS users.user_roles (
    user_id uuid NOT NULL REFERENCES users.users(id) ON DELETE CASCADE,
    role_name varchar(50) NOT NULL REFERENCES users.roles(name) ON DELETE CASCADE,
    PRIMARY KEY (user_id, role_name)
);
CREATE INDEX IF NOT EXISTS ix_user_roles_role_name ON users.user_roles (role_name);
`;

export async function migrateUsersModule(pool: PgPool): Promise<void> {
  await applyModuleSchemaMigration({
    pool,
    schemaName: USERS_SCHEMA,
    version: "20261202105234_InitialCreate",
    domainDdlSql: USERS_DOMAIN_DDL,
    seedSqlOrHook: async (client: PgPoolClient) => {
      for (const perm of ALL_PERMISSIONS) {
        await client.query(
          "INSERT INTO users.permissions (code) VALUES ($1) ON CONFLICT (code) DO NOTHING",
          [perm],
        );
      }

      const roleNames: RoleName[] = ["Admin", "CatalogManager", "WarehouseOperator", "Customer"];
      for (const roleName of roleNames) {
        await client.query(
          "INSERT INTO users.roles (name) VALUES ($1) ON CONFLICT (name) DO NOTHING",
          [roleName],
        );
        for (const permCode of ROLE_PERMISSION_GRANTS[roleName]) {
          await client.query(
            `INSERT INTO users.role_permissions (role_name, permission_code)
             VALUES ($1, $2)
             ON CONFLICT (role_name, permission_code) DO NOTHING`,
            [roleName, permCode],
          );
        }
      }
    },
  });
  // Bounded outbox retries: attempt_count + next_attempt_on_utc (columns come from the common outbox DDL).
  await applyModuleSchemaMigration({
    pool,
    schemaName: USERS_SCHEMA,
    version: "20261206083815_OutboxRetries",
    domainDdlSql: "",
  });
}
