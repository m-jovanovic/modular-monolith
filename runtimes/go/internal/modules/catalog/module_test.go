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
