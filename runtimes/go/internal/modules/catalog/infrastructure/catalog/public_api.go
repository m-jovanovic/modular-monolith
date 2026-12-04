package catalog

import (
	"context"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/publicapi"
)

type CatalogPublicAPIImpl struct {
	pool *pgxpool.Pool
}

func NewCatalogPublicAPI(pool *pgxpool.Pool) publicapi.CatalogPublicAPI {
	return &CatalogPublicAPIImpl{pool: pool}
}

func (c *CatalogPublicAPIImpl) GetActiveProductsByIDs(ctx context.Context, productIDs []uuid.UUID) (map[uuid.UUID]publicapi.ProductSnapshot, error) {
	result := make(map[uuid.UUID]publicapi.ProductSnapshot)
	if len(productIDs) == 0 {
		return result, nil
	}

	const sql = `
		SELECT id, sku, name, unit_price::float8, currency, weight_grams
		FROM catalog.products
		WHERE id = ANY($1) AND status = 'Active'`

	rows, err := c.pool.Query(ctx, sql, productIDs)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	for rows.Next() {
		var snap publicapi.ProductSnapshot
		if err := rows.Scan(&snap.ProductID, &snap.SKU, &snap.Name, &snap.UnitPrice, &snap.Currency, &snap.WeightGrams); err != nil {
			return nil, err
		}
		snap.UnitPrice = domain.RoundMoney(snap.UnitPrice)
		result[snap.ProductID] = snap
	}
	return result, rows.Err()
}
