package common_test

import (
	"context"
	"os"
	"strings"
	"sync"
	"testing"
	"testing/fstest"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
)

const (
	migrationSchema   = "migration_test"
	migrationBaseline = `
CREATE SCHEMA IF NOT EXISTS migration_test;
CREATE TABLE IF NOT EXISTS migration_test."__EFMigrationsHistory" (
    migration_id character varying(150) NOT NULL PRIMARY KEY,
    product_version character varying(32) NOT NULL
);
CREATE TABLE IF NOT EXISTS migration_test.widgets (id integer PRIMARY KEY, legacy text NULL);
INSERT INTO migration_test."__EFMigrationsHistory" (migration_id, product_version)
VALUES ('20260101000000_InitialCreate', '11.0.0')
ON CONFLICT DO NOTHING;
`
	addColor  = "ALTER TABLE migration_test.widgets ADD COLUMN color text NOT NULL DEFAULT 'red';"
	dropOld   = "ALTER TABLE migration_test.widgets DROP COLUMN legacy;\nINSERT INTO migration_test.widgets (id) VALUES (100);"
	failsHalf = "INSERT INTO migration_test.widgets (id) VALUES (200);\nSELECT 1 / 0;"
)

// migrationFiles builds a module's database folder: the baseline plus name, SQL pairs.
func migrationFiles(pairs ...string) fstest.MapFS {
	files := fstest.MapFS{"schema.sql": {Data: []byte(migrationBaseline)}}
	for i := 0; i < len(pairs); i += 2 {
		files[pairs[i]] = &fstest.MapFile{Data: []byte(pairs[i+1])}
	}
	return files
}

func migrationTestPool(t *testing.T) *pgxpool.Pool {
	t.Helper()
	dbURL := os.Getenv("APP_TEST_DATABASE_URL")
	if dbURL == "" {
		t.Skip("APP_TEST_DATABASE_URL not set")
	}
	pool, err := common.NewPgPool(context.Background(), dbURL)
	if err != nil {
		t.Fatal(err)
	}
	drop := func() {
		if _, err := pool.Exec(context.Background(), "DROP SCHEMA IF EXISTS migration_test CASCADE"); err != nil {
			t.Fatal(err)
		}
	}
	drop()
	t.Cleanup(func() { drop(); pool.Close() })
	return pool
}

func mustMigrate(t *testing.T, pool *pgxpool.Pool, files fstest.MapFS) {
	t.Helper()
	if err := common.ApplyModuleSchema(context.Background(), pool, migrationSchema, files); err != nil {
		t.Fatal(err)
	}
}

func queryString(t *testing.T, pool *pgxpool.Pool, sql string) string {
	t.Helper()
	var value string
	if err := pool.QueryRow(context.Background(), sql).Scan(&value); err != nil {
		t.Fatalf("%s: %v", sql, err)
	}
	return value
}

func assertQuery(t *testing.T, pool *pgxpool.Pool, sql, want string) {
	t.Helper()
	if got := queryString(t, pool, sql); got != want {
		t.Fatalf("%s: got %q, want %q", sql, got, want)
	}
}

const (
	appliedIDs = `SELECT string_agg(migration_id, ',' ORDER BY migration_id) FROM migration_test."__EFMigrationsHistory"`
	widgetIDs  = `SELECT coalesce(string_agg(id::text, ',' ORDER BY id), '') FROM migration_test.widgets`
)

func TestMigrationsRunInOrderOnAFreshDatabaseAndOnlyOnce(t *testing.T) {
	pool := migrationTestPool(t)
	files := migrationFiles("0002_add_color.sql", addColor, "0003_drop_legacy.sql", dropOld)

	mustMigrate(t, pool, files)
	assertQuery(t, pool, appliedIDs, "0002_add_color,0003_drop_legacy,20260101000000_InitialCreate")
	assertQuery(t, pool, `SELECT count(*)::text FROM migration_test."__EFMigrationsHistory" WHERE length(checksum) = 64`, "3")

	// None of the additive statements can run twice, and re-running the baseline would recreate what they dropped.
	mustMigrate(t, pool, files)
	assertQuery(t, pool, widgetIDs, "100")
	assertQuery(t, pool, `SELECT string_agg(column_name, ',' ORDER BY column_name) FROM information_schema.columns
		WHERE table_schema = 'migration_test' AND table_name = 'widgets'`, "color,id")
}

func TestAnExistingDatabaseKeepsItsRowsAndGetsOnlyTheNewMigration(t *testing.T) {
	pool := migrationTestPool(t)
	ctx := context.Background()
	// What EF Core or an older version leaves behind: the baseline, no checksum column, and a migration this
	// runtime does not know.
	if _, err := pool.Exec(ctx, migrationBaseline+`
		INSERT INTO migration_test.widgets (id) VALUES (1), (2);
		INSERT INTO migration_test."__EFMigrationsHistory" VALUES ('20270101000000_AddedByEfCore', '11.0.0');`); err != nil {
		t.Fatal(err)
	}

	mustMigrate(t, pool, migrationFiles("0002_add_color.sql", addColor))
	assertQuery(t, pool, widgetIDs, "1,2")
	assertQuery(t, pool, "SELECT string_agg(color, ',') FROM migration_test.widgets", "red,red")
	assertQuery(t, pool, appliedIDs, "0002_add_color,20260101000000_InitialCreate,20270101000000_AddedByEfCore")
	assertQuery(t, pool, `SELECT migration_id FROM migration_test."__EFMigrationsHistory" WHERE checksum IS NULL`,
		"20270101000000_AddedByEfCore")
}

func TestAnEditedMigrationIsRefusedAndLineEndingsAreNotAnEdit(t *testing.T) {
	pool := migrationTestPool(t)
	sql := addColor + "\n-- end\n"
	mustMigrate(t, pool, migrationFiles("0002_add_color.sql", sql))

	windows := migrationFiles("0002_add_color.sql", strings.ReplaceAll(sql, "\n", "\r\n"))
	windows["schema.sql"].Data = []byte(strings.ReplaceAll(migrationBaseline, "\n", "\r\n"))
	mustMigrate(t, pool, windows)

	editedBaseline := migrationFiles("0002_add_color.sql", sql)
	editedBaseline["schema.sql"].Data = []byte(strings.Replace(migrationBaseline, "legacy text", "legacy integer", 1))
	for id, files := range map[string]fstest.MapFS{
		"0002_add_color":               migrationFiles("0002_add_color.sql", strings.Replace(sql, "red", "blue", 1)),
		"20260101000000_InitialCreate": editedBaseline,
	} {
		err := common.ApplyModuleSchema(context.Background(), pool, migrationSchema, files)
		if err == nil {
			t.Fatalf("editing %s was not refused", id)
		}
		for _, part := range []string{"migration_test", id + " was edited", "0003_<name>", "disposable local database"} {
			if !strings.Contains(err.Error(), part) {
				t.Fatalf("error %q does not mention %q", err, part)
			}
		}
	}
}

func TestAFailingMigrationRollsBackAndKeepsTheEarlierOnes(t *testing.T) {
	pool := migrationTestPool(t)
	err := common.ApplyModuleSchema(context.Background(), pool, migrationSchema,
		migrationFiles("0002_add_color.sql", addColor, "0003_fails.sql", failsHalf))
	if err == nil || !strings.Contains(err.Error(), "0003_fails failed and was rolled back") {
		t.Fatalf("unexpected error: %v", err)
	}
	assertQuery(t, pool, appliedIDs, "0002_add_color,20260101000000_InitialCreate")
	assertQuery(t, pool, widgetIDs, "")

	mustMigrate(t, pool, migrationFiles("0002_add_color.sql", addColor, "0003_fails.sql", dropOld))
	assertQuery(t, pool, widgetIDs, "100")

	cancelled, cancel := context.WithCancel(context.Background())
	cancel()
	if err := common.ApplyModuleSchema(cancelled, pool, migrationSchema, migrationFiles()); err == nil {
		t.Fatal("a cancelled context must fail")
	}
}

func TestInstancesStartingTogetherApplyEachMigrationOnce(t *testing.T) {
	pool := migrationTestPool(t)
	files := migrationFiles("0002_add_color.sql", addColor, "0003_drop_legacy.sql", dropOld)
	errs := make([]error, 4)
	var wg sync.WaitGroup
	for i := range errs {
		wg.Go(func() { errs[i] = common.ApplyModuleSchema(context.Background(), pool, migrationSchema, files) })
	}
	wg.Wait()
	for _, err := range errs {
		if err != nil {
			t.Fatal(err)
		}
	}
	assertQuery(t, pool, appliedIDs, "0002_add_color,0003_drop_legacy,20260101000000_InitialCreate")
	assertQuery(t, pool, widgetIDs, "100")
}

func TestMigrationFilesMustBeNumberedWithoutGaps(t *testing.T) {
	noID := migrationFiles()
	noID["schema.sql"].Data = []byte("CREATE SCHEMA IF NOT EXISTS migration_test;")
	for want, files := range map[string]fstest.MapFS{
		"unexpected migration file 0003_b.sql": migrationFiles("0003_b.sql", addColor),
		"unexpected migration file 0002_b.sql": migrationFiles("0002_a.sql", addColor, "0002_b.sql", addColor),
		"unexpected migration file 0004_c.sql": migrationFiles("0002_a.sql", addColor, "0004_c.sql", addColor),
		"unexpected migration file 0001_a.sql": migrationFiles("0001_a.sql", addColor),
		"unexpected migration file 0002-A.sql": migrationFiles("0002-A.sql", addColor),
		"unexpected migration file color.sql":  migrationFiles("color.sql", addColor),
		"must end by inserting its own id":     noID,
		"schema.sql: file does not exist":      {},
	} {
		err := common.ApplyModuleSchema(context.Background(), nil, migrationSchema, files)
		if err == nil || !strings.Contains(err.Error(), want) {
			t.Errorf("want %q, got %v", want, err)
		}
	}
}
