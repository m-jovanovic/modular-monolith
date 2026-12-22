package database

import (
	"context"
	"embed"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
)

const SchemaName = "shipments"

// migrations holds the module's baseline (schema.sql, identical in every runtime) and the numbered migrations
// next to it (0002_add_column.sql, 0003_...), which the build picks up on their own.
//
//go:embed *.sql
var migrations embed.FS

func Migrate(ctx context.Context, pool *pgxpool.Pool) error {
	return common.ApplyModuleSchema(ctx, pool, SchemaName, migrations)
}
