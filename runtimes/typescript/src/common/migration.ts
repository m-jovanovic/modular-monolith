import type { PgPool, PgPoolClient } from "./database.js";

const VALID_SCHEMA_REGEX = /^[a-z][a-z0-9_]*$/;

export interface ModuleSchemaRegistration {
  readonly moduleName: string;
  readonly schemaName: string;
  readonly dbContext: string;
}

export class ModuleSchemaRegistry {
  private readonly items: ModuleSchemaRegistration[] = [];

  public register(registration: ModuleSchemaRegistration): void {
    if (!this.items.some((i) => i.schemaName === registration.schemaName)) {
      this.items.push(registration);
    }
  }

  public getModules(): readonly ModuleSchemaRegistration[] {
    return [...this.items].sort((a, b) =>
      a.moduleName < b.moduleName ? -1 : a.moduleName > b.moduleName ? 1 : 0,
    );
  }
}

export function buildCommonSchemaDdl(schemaName: string): string {
  if (!VALID_SCHEMA_REGEX.test(schemaName)) {
    throw new Error(`Invalid PostgreSQL schema identifier: '${schemaName}'`);
  }

  return `
CREATE SCHEMA IF NOT EXISTS ${schemaName};

CREATE TABLE IF NOT EXISTS ${schemaName}.schema_migrations (
    version varchar(150) PRIMARY KEY,
    applied_at_utc timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS ${schemaName}.outbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    trace_parent varchar(128) NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NULL,
    error varchar(2000) NULL
);
ALTER TABLE ${schemaName}.outbox_messages ADD COLUMN IF NOT EXISTS attempt_count integer NOT NULL DEFAULT 0;
ALTER TABLE ${schemaName}.outbox_messages ADD COLUMN IF NOT EXISTS next_attempt_on_utc timestamptz NULL;
CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
    ON ${schemaName}.outbox_messages (processed_on_utc, occurred_on_utc);

CREATE TABLE IF NOT EXISTS ${schemaName}.outbox_message_consumers (
    outbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (outbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS ${schemaName}.inbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NOT NULL
);

CREATE TABLE IF NOT EXISTS ${schemaName}.inbox_message_consumers (
    inbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (inbox_message_id, name)
);
`;
}

export async function applyModuleSchemaMigration(params: {
  pool: PgPool;
  schemaName: string;
  version: string;
  domainDdlSql: string;
  seedSqlOrHook?: (client: PgPoolClient) => Promise<void>;
}): Promise<void> {
  const { pool, schemaName, version, domainDdlSql, seedSqlOrHook } = params;
  if (!VALID_SCHEMA_REGEX.test(schemaName)) {
    throw new Error(`Invalid schema name '${schemaName}'.`);
  }

  const client = await pool.connect();
  try {
    await client.query("BEGIN");
    await client.query(buildCommonSchemaDdl(schemaName));
    if (domainDdlSql.trim().length > 0) {
      await client.query(domainDdlSql);
    }
    if (seedSqlOrHook) {
      await seedSqlOrHook(client);
    }
    await client.query(
      `INSERT INTO ${schemaName}.schema_migrations (version, applied_at_utc) VALUES ($1, now()) ON CONFLICT (version) DO NOTHING`,
      [version],
    );
    await client.query("COMMIT");
  } catch (err) {
    await client.query("ROLLBACK");
    throw err;
  } finally {
    client.release();
  }
}
