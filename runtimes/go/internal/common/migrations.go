package common

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io/fs"
	"regexp"
	"strings"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

// migrationLockKey serialises schema migrations across every runtime and instance that shares the database.
const migrationLockKey = "modular-monolith:migrations"

const baselineFile = "schema.sql"

var (
	// baselineIDRe finds the history row that the baseline itself records, the one EF Core writes for InitialCreate.
	baselineIDRe    = regexp.MustCompile(`"__EFMigrationsHistory" \(migration_id, product_version\)\s+VALUES \('([^']+)'`)
	migrationFileRe = regexp.MustCompile(`^(\d{4}_[a-z0-9_]+)\.sql$`)
)

type migration struct {
	id  string
	sql string
}

// checksum is the SHA-256 of the SQL without surrounding whitespace and with LF line endings, so a Windows
// checkout and every runtime get the same value.
func (m migration) checksum() string {
	sum := sha256.Sum256([]byte(strings.Trim(strings.ReplaceAll(m.sql, "\r\n", "\n"), " \t\n")))
	return hex.EncodeToString(sum[:])
}

// ApplyModuleSchema brings a module's schema up to date: first the baseline (schema.sql), then the numbered
// migrations next to it (0002_name.sql, 0003_name.sql, ...) in order. Each one runs once per database, in its own
// transaction together with its row in <schema>."__EFMigrationsHistory", the table EF Core uses, so any runtime can
// start on a database another runtime created. A migration that was edited after it was applied is an error.
func ApplyModuleSchema(ctx context.Context, pool *pgxpool.Pool, schema string, files fs.FS) error {
	migrations, err := loadMigrations(files)
	if err != nil {
		return fmt.Errorf("schema %q: %w", schema, err)
	}
	for _, m := range migrations {
		if err := applyMigration(ctx, pool, schema, m, len(migrations)+1); err != nil {
			return fmt.Errorf("schema %q: %w", schema, err)
		}
	}
	return nil
}

// loadMigrations returns the baseline followed by the numbered migrations, which must run from 0002 without gaps.
func loadMigrations(files fs.FS) ([]migration, error) {
	baseline, err := fs.ReadFile(files, baselineFile)
	if err != nil {
		return nil, err
	}
	id := baselineIDRe.FindSubmatch(baseline)
	if id == nil {
		return nil, fmt.Errorf(`%s must end by inserting its own id into "__EFMigrationsHistory"`, baselineFile)
	}
	migrations := []migration{{id: string(id[1]), sql: string(baseline)}}

	names, err := fs.Glob(files, "*.sql") // sorted by name
	if err != nil {
		return nil, err
	}
	for _, name := range names {
		if name == baselineFile {
			continue
		}
		match := migrationFileRe.FindStringSubmatch(name)
		number := fmt.Sprintf("%04d", len(migrations)+1)
		if match == nil || !strings.HasPrefix(name, number+"_") {
			return nil, fmt.Errorf("unexpected migration file %s: migrations are named NNNN_snake_case_name.sql and "+
				"numbered from 0002 without gaps or duplicates, so the next one here is %s_<name>.sql", name, number)
		}
		sql, err := fs.ReadFile(files, name)
		if err != nil {
			return nil, err
		}
		migrations = append(migrations, migration{id: match[1], sql: string(sql)})
	}
	return migrations, nil
}

// applyMigration runs one migration unless the history already holds it. The advisory lock lasts until the
// transaction ends and the history is read under it, so of several instances starting together one runs it.
func applyMigration(ctx context.Context, pool *pgxpool.Pool, schema string, m migration, nextNumber int) error {
	history := pgx.Identifier{schema, "__EFMigrationsHistory"}.Sanitize()
	// EF Core creates the history table without this column and names the columns it writes, so it is not affected.
	addChecksum := "ALTER TABLE " + history + " ADD COLUMN IF NOT EXISTS checksum character varying(64) NULL"

	return pgx.BeginFunc(ctx, pool, func(tx pgx.Tx) error {
		if _, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock(hashtextextended($1, 0))", migrationLockKey); err != nil {
			return err
		}
		var historyExists bool
		if err := tx.QueryRow(ctx, "SELECT to_regclass($1) IS NOT NULL", history).Scan(&historyExists); err != nil {
			return err
		}
		if historyExists {
			if _, err := tx.Exec(ctx, addChecksum); err != nil {
				return err
			}
			var applied *string
			err := tx.QueryRow(ctx, "SELECT checksum FROM "+history+" WHERE migration_id = $1", m.id).Scan(&applied)
			switch {
			case errors.Is(err, pgx.ErrNoRows): // not applied yet
			case err != nil:
				return err
			case applied == nil: // applied by EF Core or by a version that kept no checksums
				_, err := tx.Exec(ctx, "UPDATE "+history+" SET checksum = $1 WHERE migration_id = $2", m.checksum(), m.id)
				return err
			case *applied != m.checksum():
				return fmt.Errorf("migration %s was edited after this database applied it, so the edit was not applied. "+
					"Restore the original file and put the change in a new migration (%04d_<name>). "+
					"Only if this is a disposable local database, recreate it instead", m.id, nextNumber)
			default:
				return nil
			}
		}

		if _, err := tx.Exec(ctx, m.sql); err != nil {
			return fmt.Errorf("migration %s failed and was rolled back: %w", m.id, err)
		}
		if _, err := tx.Exec(ctx, addChecksum); err != nil {
			return err
		}
		// The baseline has already inserted its own row.
		_, err := tx.Exec(ctx, "INSERT INTO "+history+" (migration_id, product_version, checksum) VALUES ($1, 'sql', $2) "+
			"ON CONFLICT (migration_id) DO UPDATE SET checksum = EXCLUDED.checksum", m.id, m.checksum())
		return err
	})
}
