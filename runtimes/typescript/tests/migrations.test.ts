import assert from "node:assert/strict";
import { after, before, beforeEach, describe, it } from "node:test";
import { createPgPool, type PgPool } from "../src/common/database.js";
import { applyModuleSchema, assertMigrationOrder, type SchemaMigration } from "../src/common/migration.js";

const TEST_DATABASE_URL = (process.env["APP_TEST_DATABASE_URL"] ?? "").trim();

const SCHEMA = "migration_test";
const BASELINE = `
CREATE SCHEMA IF NOT EXISTS migration_test;
CREATE TABLE IF NOT EXISTS migration_test."__EFMigrationsHistory" (
    migration_id character varying(150) NOT NULL PRIMARY KEY,
    product_version character varying(32) NOT NULL
);
CREATE TABLE IF NOT EXISTS migration_test.widgets (id integer PRIMARY KEY, legacy text NULL);
INSERT INTO migration_test."__EFMigrationsHistory" (migration_id, product_version)
VALUES ('20260101000000_InitialCreate', '11.0.0')
ON CONFLICT DO NOTHING;
`;
const ADD_COLOR: SchemaMigration = {
  id: "0002_add_color",
  sql: "ALTER TABLE migration_test.widgets ADD COLUMN color text NOT NULL DEFAULT 'red';\n-- end\n",
};
const DROP_LEGACY: SchemaMigration = {
  id: "0003_drop_legacy",
  sql: "ALTER TABLE migration_test.widgets DROP COLUMN legacy;\nINSERT INTO migration_test.widgets (id) VALUES (100);",
};
const FAILS_HALFWAY: SchemaMigration = {
  id: "0003_fails",
  sql: "INSERT INTO migration_test.widgets (id) VALUES (200);\nSELECT 1 / 0;",
};

const APPLIED = `SELECT string_agg(migration_id, ',' ORDER BY migration_id) AS v FROM migration_test."__EFMigrationsHistory"`;
const WIDGETS = "SELECT coalesce(string_agg(id::text, ',' ORDER BY id), '') AS v FROM migration_test.widgets";

describe("Schema migration order", () => {
  it("numbers migrations from 0002 without gaps or duplicates", () => {
    assertMigrationOrder([]);
    assertMigrationOrder([ADD_COLOR, DROP_LEGACY]);
    for (const [unexpected, ids] of [
      ["0003_b", ["0003_b"]],
      ["0002_b", ["0002_a", "0002_b"]],
      ["0004_c", ["0002_a", "0004_c"]],
      ["0003_b", ["0003_b", "0002_a"]],
      ["0002-A", ["0002-A"]],
      ["color", ["color"]],
    ] as const) {
      assert.throws(
        () => assertMigrationOrder(ids.map((id) => ({ id, sql: "" }))),
        new RegExp(`Unexpected migration ${unexpected}:`),
      );
    }
  });
});

describe("Schema migrations on PostgreSQL", { skip: TEST_DATABASE_URL.length === 0 }, () => {
  let pool: PgPool;

  const value = async (sql: string): Promise<unknown> => (await pool.query<{ v: unknown }>(sql)).rows[0]?.v;
  const migrate = (migrations: readonly SchemaMigration[], baseline = BASELINE): Promise<void> =>
    applyModuleSchema(pool, SCHEMA, baseline, migrations);

  before(() => {
    pool = createPgPool({ connectionString: TEST_DATABASE_URL }, 4);
  });
  beforeEach(async () => {
    await pool.query("DROP SCHEMA IF EXISTS migration_test CASCADE");
  });
  after(async () => {
    await pool.query("DROP SCHEMA IF EXISTS migration_test CASCADE");
    await pool.end();
  });

  it("runs them in order on a fresh database, and only once", async () => {
    await migrate([ADD_COLOR, DROP_LEGACY]);
    assert.equal(await value(APPLIED), "0002_add_color,0003_drop_legacy,20260101000000_InitialCreate");
    assert.equal(
      await value(`SELECT count(*)::int AS v FROM migration_test."__EFMigrationsHistory" WHERE length(checksum) = 64`),
      3,
    );

    // None of the additive statements can run twice, and re-running the baseline would recreate what they dropped.
    await migrate([ADD_COLOR, DROP_LEGACY]);
    assert.equal(await value(WIDGETS), "100");
    assert.equal(
      await value(`SELECT string_agg(column_name, ',' ORDER BY column_name) AS v FROM information_schema.columns
                   WHERE table_schema = 'migration_test' AND table_name = 'widgets'`),
      "color,id",
    );
  });

  it("keeps the rows of an existing database and runs only the new migration", async () => {
    // What EF Core or an older version leaves behind: the baseline, no checksum column, and a migration this runtime
    // does not know.
    await pool.query(BASELINE);
    await pool.query("INSERT INTO migration_test.widgets (id) VALUES (1), (2)");
    await pool.query(
      `INSERT INTO migration_test."__EFMigrationsHistory" VALUES ('20270101000000_AddedByEfCore', '11.0.0')`,
    );

    await migrate([ADD_COLOR]);
    assert.equal(await value(WIDGETS), "1,2");
    assert.equal(await value("SELECT string_agg(color, ',') AS v FROM migration_test.widgets"), "red,red");
    assert.equal(
      await value(APPLIED),
      "0002_add_color,20260101000000_InitialCreate,20270101000000_AddedByEfCore",
    );
    assert.equal(
      await value(`SELECT migration_id AS v FROM migration_test."__EFMigrationsHistory" WHERE checksum IS NULL`),
      "20270101000000_AddedByEfCore",
    );
  });

  it("refuses an edited migration, but not other line endings", async () => {
    await migrate([ADD_COLOR]);
    await migrate(
      [{ ...ADD_COLOR, sql: ADD_COLOR.sql.replaceAll("\n", "\r\n") }],
      BASELINE.replaceAll("\n", "\r\n"),
    );

    for (const [edited, sql, baseline] of [
      ["0002_add_color", ADD_COLOR.sql.replace("red", "blue"), BASELINE],
      ["20260101000000_InitialCreate", ADD_COLOR.sql, BASELINE.replace("legacy text", "legacy integer")],
    ] as const) {
      await assert.rejects(migrate([{ ...ADD_COLOR, sql }], baseline), (err: Error) => {
        for (const part of ["migration_test", `${edited} was edited`, "0003_<name>", "disposable local database"]) {
          assert.ok(err.message.includes(part), `"${err.message}" does not mention "${part}"`);
        }
        return true;
      });
    }
  });

  it("rolls back a failing migration and keeps the earlier ones", async () => {
    await assert.rejects(migrate([ADD_COLOR, FAILS_HALFWAY]), /0003_fails failed and was rolled back/);
    assert.equal(await value(APPLIED), "0002_add_color,20260101000000_InitialCreate");
    assert.equal(await value(WIDGETS), "");

    await migrate([ADD_COLOR, { ...DROP_LEGACY, id: FAILS_HALFWAY.id }]);
    assert.equal(await value(WIDGETS), "100");
  });

  it("applies each migration once when instances start together", async () => {
    await Promise.all(Array.from({ length: 4 }, () => migrate([ADD_COLOR, DROP_LEGACY])));
    assert.equal(await value(APPLIED), "0002_add_color,0003_drop_legacy,20260101000000_InitialCreate");
    assert.equal(await value(WIDGETS), "100");
  });

  it("refuses a baseline that does not record its own id", async () => {
    await assert.rejects(migrate([], "CREATE SCHEMA migration_test;"), /must end by inserting its own id/);
  });
});
