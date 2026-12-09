package common

import (
	"context"
	"fmt"
	"strings"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

// NewPgPool initializes a PostgreSQL connection pool via pgxpool.
func NewPgPool(ctx context.Context, databaseURL string) (*pgxpool.Pool, error) {
	poolCfg, err := pgxpool.ParseConfig(databaseURL)
	if err != nil {
		return nil, fmt.Errorf("parse database config: %w", err)
	}
	// pgx caches prepared statements, so PostgreSQL would switch to generic plans that can't prune the
	// optional filters (`$1 IS NULL OR column = $1`). Custom plans keep each call's plan specific.
	poolCfg.ConnConfig.RuntimeParams["plan_cache_mode"] = "force_custom_plan"
	// All six runtimes cap their pool at 64 connections, so they offer PostgreSQL the same concurrency.
	poolCfg.MaxConns = 64
	poolCfg.MinConns = 2
	pool, err := pgxpool.NewWithConfig(ctx, poolCfg)
	if err != nil {
		return nil, fmt.Errorf("create pgx pool: %w", err)
	}
	if err := pool.Ping(ctx); err != nil {
		pool.Close()
		return nil, fmt.Errorf("ping postgres: %w", err)
	}
	return pool, nil
}

// VerifyZeroPublicSchemaTables fails startup if any BASE TABLE exists in PostgreSQL's public schema.
func VerifyZeroPublicSchemaTables(ctx context.Context, pool *pgxpool.Pool) error {
	const sql = `
		SELECT table_name
		FROM information_schema.tables
		WHERE table_schema = 'public'
		  AND table_type = 'BASE TABLE'
		ORDER BY table_name`

	rows, err := pool.Query(ctx, sql)
	if err != nil {
		return fmt.Errorf("query public schema tables: %w", err)
	}
	defer rows.Close()

	var leaked []string
	for rows.Next() {
		var name string
		if err := rows.Scan(&name); err != nil {
			return err
		}
		leaked = append(leaked, name)
	}
	if err := rows.Err(); err != nil {
		return err
	}
	if len(leaked) > 0 {
		return fmt.Errorf("schema isolation violation: tables found in 'public' schema: %s", strings.Join(leaked, ", "))
	}
	return nil
}

// CheckSchemaReady verifies connectivity and existence of a module schema for /ready health reporting.
func CheckSchemaReady(ctx context.Context, pool *pgxpool.Pool, schemaName string) error {
	const sql = `
		SELECT EXISTS (
			SELECT 1
			FROM information_schema.schemata
			WHERE schema_name = $1
		)`
	var exists bool
	if err := pool.QueryRow(ctx, sql, schemaName).Scan(&exists); err != nil {
		return err
	}
	if !exists {
		return fmt.Errorf("schema '%s' does not exist", schemaName)
	}
	return nil
}

type ambientTxState struct {
	tx         pgx.Tx
	postCommit []func()
}

type txCtxKey struct{}

// AmbientTx retrieves an active ambient pgx.Tx (created by ExecuteWithNewTx) from ctx if present.
func AmbientTx(ctx context.Context) (pgx.Tx, func(fn func()), bool) {
	st, ok := ctx.Value(txCtxKey{}).(*ambientTxState)
	if !ok || st == nil {
		return nil, nil, false
	}
	return st.tx, func(fn func()) {
		st.postCommit = append(st.postCommit, fn)
	}, true
}

// ExecuteWithNewTx begins a new pgx.Tx, attaches it as an ambient transaction on ctx, commits on success, and fires post-commit hooks.
func ExecuteWithNewTx(ctx context.Context, pool *pgxpool.Pool, fn func(txCtx context.Context, tx pgx.Tx) error) error {
	tx, err := pool.Begin(ctx)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	state := &ambientTxState{tx: tx}
	txCtx := context.WithValue(ctx, txCtxKey{}, state)

	if err := fn(txCtx, tx); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	for _, cb := range state.postCommit {
		cb()
	}
	return nil
}

// RunInTx executes fn inside an ambient transaction if one exists in ctx, or begins and commits a new transaction.
func RunInTx(ctx context.Context, pool *pgxpool.Pool, fn func(ctx context.Context, tx pgx.Tx, afterCommit func(func())) error) error {
	if tx, onCommit, ok := AmbientTx(ctx); ok {
		return fn(ctx, tx, onCommit)
	}

	tx, err := pool.Begin(ctx)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	var callbacks []func()
	addCallback := func(cb func()) {
		callbacks = append(callbacks, cb)
	}

	if err := fn(ctx, tx, addCallback); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	for _, cb := range callbacks {
		cb()
	}
	return nil
}

// migrationLockKey serialises schema migrations across every runtime and instance that shares the database.
const migrationLockKey = "modular-monolith:migrations"

// ApplyModuleSchema applies a module's single cumulative migration. The DDL is idempotent and matches the .NET
// runtime's EF Core InitialCreate exactly (including its __EFMigrationsHistory row), so any runtime can start
// on a database another runtime created.
func ApplyModuleSchema(ctx context.Context, pool *pgxpool.Pool, ddl string) error {
	tx, err := pool.Begin(ctx)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback(ctx) }()
	if _, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock(hashtextextended($1, 0))", migrationLockKey); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, ddl); err != nil {
		return err
	}
	return tx.Commit(ctx)
}
