package catalog_test

import (
	"context"
	"net/http"
	"strings"
	"testing"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/tests/moduletest"
)

func TestCatalogEndpointsReturn500WhenTheDatabaseFails(t *testing.T) {
	uid := uuid.New()
	mod := catalog.New(moduletest.ClosedPool(t), common.Clock(common.SystemClock), moduletest.NewBus(), nil, moduletest.Outbox)
	srv := moduletest.NewServer(t, uid, "catalog:modify")
	mod.MapEndpoints(srv.Router, srv.Guard)
	id := uid.String()
	product := `{"categoryId":"` + id + `","sku":"SKU-1","name":"Widget","description":"d","unitPrice":10,"currency":"USD","weightGrams":100,"initialStockQuantity":1,"reorderThreshold":1}`
	srv.ExpectStatus(t, http.StatusInternalServerError, []moduletest.Route{
		{http.MethodGet, "/api/catalog/categories", ""},
		{http.MethodPost, "/api/catalog/categories", `{"slug":"compute","name":"Compute","description":"d"}`},
		{http.MethodGet, "/api/catalog/products?search=x&status=Active&categoryId=" + id, ""},
		{http.MethodGet, "/api/catalog/products/" + id, ""},
		{http.MethodPost, "/api/catalog/products", product},
		{http.MethodPost, "/api/catalog/products/" + id + "/publish", ""},
		{http.MethodPut, "/api/catalog/products/" + id, `{"name":"Widget","description":"d","weightGrams":100}`},
		{http.MethodPut, "/api/catalog/products/" + id + "/price", `{"unitPrice":12}`},
		{http.MethodPost, "/api/catalog/products/" + id + "/discontinue", ""},
	})
	srv.ExpectStatus(t, http.StatusBadRequest, []moduletest.Route{
		{http.MethodPost, "/api/catalog/categories", `{"slug":"bad slug!","name":""}`},
		{http.MethodPost, "/api/catalog/products", `{"sku":""}`},
		{http.MethodPost, "/api/catalog/products", strings.Replace(product, `"weightGrams":100`, `"weightGrams":100,"publishImmediately":null`, 1)},
		{http.MethodPost, "/api/catalog/products", strings.Replace(product, `"USD"`, `"US "`, 1)},
		{http.MethodPost, "/api/catalog/products", strings.Replace(product, `"USD"`, `" USD"`, 1)},
		{http.MethodPost, "/api/catalog/products", strings.Replace(product, `"weightGrams":100`, `"weightGrams":2147483648`, 1)},
		{http.MethodPut, "/api/catalog/products/" + id, `{"name":"Widget","weightGrams":2147483648}`},
		{http.MethodPut, "/api/catalog/products/" + id + "/price", `{"unitPrice":-1}`},
	})
	if _, err := mod.PublicAPI.GetActiveProductsByIDs(context.Background(), []uuid.UUID{uid}); err == nil {
		t.Error("expected the public API to fail on a closed pool")
	}
	if err := mod.SeedDemoCatalog(context.Background()); err == nil {
		t.Error("expected seeding to fail on a closed pool")
	}
}

// With a real, empty database every command answers 404.
func TestCatalogEndpointsAgainstAnEmptyDatabase(t *testing.T) {
	pool := moduletest.IsolatedDatabase(t, "catalog")
	if err := catalog.Migrate(context.Background(), pool); err != nil {
		t.Fatal(err)
	}
	uid := uuid.New()
	mod := catalog.New(pool, common.Clock(common.SystemClock), moduletest.NewBus(), nil, moduletest.Outbox)
	srv := moduletest.NewServer(t, uid, "catalog:modify")
	mod.MapEndpoints(srv.Router, srv.Guard)
	id := uuid.New().String()
	srv.ExpectStatus(t, http.StatusNotFound, []moduletest.Route{
		{http.MethodPost, "/api/catalog/products/" + id + "/publish", ""},
		{http.MethodPut, "/api/catalog/products/" + id, `{"name":"Widget","description":"d","weightGrams":100}`},
		{http.MethodPut, "/api/catalog/products/" + id + "/price", `{"unitPrice":12}`},
		{http.MethodPost, "/api/catalog/products/" + id + "/discontinue", ""},
	})
}

func TestSeedDemoCatalogSkipsExistingCatalog(t *testing.T) {
	ctx := t.Context()
	pool := moduletest.IsolatedDatabase(t, "catalog_existing")
	if err := catalog.Migrate(ctx, pool); err != nil {
		t.Fatal(err)
	}
	mod := catalog.New(pool, common.Clock(common.SystemClock), moduletest.NewBus(), nil, moduletest.Outbox)
	// Unrelated and mixed catalogs, a custom SKU, a missing earlier product,
	// two empty demo categories, and the right SKUs assigned to the wrong categories.
	for _, step := range []struct {
		sql                  string
		categories, products int
	}{
		{`INSERT INTO catalog.categories (id, slug, name, description, created_at_utc) VALUES (gen_random_uuid(), 'equipment', 'Equipment', '', now())`, 1, 0},
		{`INSERT INTO catalog.categories (id, slug, name, description, created_at_utc) VALUES (gen_random_uuid(), 'compute-nodes', 'Compute', '', now())`, 2, 0},
		{`DELETE FROM catalog.categories WHERE slug = 'equipment';
		  INSERT INTO catalog.products (id, category_id, sku, name, description, unit_price, currency, weight_grams, status, created_at_utc, updated_at_utc)
		  SELECT gen_random_uuid(), id, 'CUSTOM', 'Custom', '', 1, 'USD', 1, 'Draft', now(), now() FROM catalog.categories`, 1, 1},
		{`UPDATE catalog.products SET sku = 'GPU-MOD-H200'`, 1, 1},
		{`DELETE FROM catalog.products;
		  INSERT INTO catalog.categories (id, slug, name, description, created_at_utc) VALUES (gen_random_uuid(), 'optical-networking', 'Optical', '', now())`, 2, 0},
		{`INSERT INTO catalog.products (id, category_id, sku, name, description, unit_price, currency, weight_grams, status, created_at_utc, updated_at_utc)
		  SELECT gen_random_uuid(), id, CASE slug WHEN 'compute-nodes' THEN 'SRV-BLADE-X2' ELSE 'GPU-MOD-H200' END, 'Custom', '', 1, 'USD', 1, 'Draft', now(), now() FROM catalog.categories`, 2, 2},
	} {
		if _, err := pool.Exec(ctx, step.sql); err != nil {
			t.Fatal(err)
		}
		if err := mod.SeedDemoCatalog(ctx); err != nil {
			t.Fatal(err)
		}
		var categories, products int
		if err := pool.QueryRow(ctx, "SELECT (SELECT COUNT(*) FROM catalog.categories), (SELECT COUNT(*) FROM catalog.products)").Scan(&categories, &products); err != nil || categories != step.categories || products != step.products {
			t.Fatalf("after %s got %d categories and %d products (%v)", step.sql, categories, products, err)
		}
	}
}

func TestInterruptedDemoCatalogSeedResumesWithoutRewritingData(t *testing.T) {
	ctx := t.Context()
	pool := moduletest.IsolatedDatabase(t, "catalog_seed")
	if err := catalog.Migrate(ctx, pool); err != nil {
		t.Fatal(err)
	}
	mod := catalog.New(pool, common.Clock(common.SystemClock), moduletest.NewBus(), nil, moduletest.Outbox)
	id := uuid.New()
	if _, err := pool.Exec(ctx, "INSERT INTO catalog.categories (id, slug, name, description, created_at_utc) VALUES ($1,'compute-nodes','Customized','',now())", id); err != nil {
		t.Fatal(err)
	}
	if _, err := pool.Exec(ctx, "ALTER TABLE catalog.products ADD CONSTRAINT reject_demo CHECK (sku <> 'GPU-MOD-H200')"); err != nil {
		t.Fatal(err)
	}
	if err := mod.SeedDemoCatalog(ctx); err == nil {
		t.Fatal("a product write failure must stop seeding")
	}
	if _, err := pool.Exec(ctx, "ALTER TABLE catalog.products DROP CONSTRAINT reject_demo"); err != nil {
		t.Fatal(err)
	}
	for range 2 {
		if err := mod.SeedDemoCatalog(ctx); err != nil {
			t.Fatal(err)
		}
		var total, attached int
		if err := pool.QueryRow(ctx, "SELECT COUNT(*), COUNT(*) FILTER (WHERE c.name = 'Customized' AND c.id = $1) FROM catalog.products p JOIN catalog.categories c ON c.id = p.category_id", id).Scan(&total, &attached); err != nil || total != 6 || attached != 2 {
			t.Fatalf("expected six products, two on the original category: %d, %d (%v)", total, attached, err)
		}
	}
}
