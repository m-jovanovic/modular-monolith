package presentation_test

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	catapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application"
	catdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/domain"
	catpres "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/presentation"
)

type failingCatalogStore struct{ err error }

func (f failingCatalogStore) CategoryExistsBySlug(context.Context, string) (bool, error) { return false, f.err }
func (f failingCatalogStore) GetCategoryByID(context.Context, uuid.UUID) (*catdomain.Category, error) {
	return nil, f.err
}
func (f failingCatalogStore) InsertCategory(context.Context, *catdomain.Category) error { return f.err }
func (f failingCatalogStore) QueryCategories(context.Context) ([]catapp.CategoryResponse, error) {
	return nil, f.err
}
func (f failingCatalogStore) ProductExistsBySKU(context.Context, string) (bool, error) { return false, f.err }
func (f failingCatalogStore) GetProductByID(context.Context, uuid.UUID) (*catdomain.Product, error) {
	return nil, f.err
}
func (f failingCatalogStore) InsertProduct(context.Context, *catdomain.Product) error { return f.err }
func (f failingCatalogStore) SaveProduct(context.Context, *catdomain.Product) error   { return f.err }
func (f failingCatalogStore) QueryProductByID(context.Context, uuid.UUID) (*catapp.ProductResponse, error) {
	return nil, f.err
}
func (f failingCatalogStore) SearchProducts(context.Context, string, *uuid.UUID, string, int, int) (application.PagedList[catapp.ProductResponse], error) {
	return application.PagedList[catapp.ProductResponse]{}, f.err
}

type noopClock struct{}

func (noopClock) NowUTC() time.Time { return time.Now().UTC() }

type noopBus struct{}

func (noopBus) Publish(context.Context, application.IntegrationEvent) error { return nil }

type noopCache struct{}

func (noopCache) Get(string) (any, bool)         { return nil, false }
func (noopCache) Set(string, any, time.Duration) {}
func (noopCache) Remove(string)                  {}

type allowVerifier struct{ uid uuid.UUID }

func (v allowVerifier) VerifyToken(string) (application.TokenClaims, error) {
	return application.TokenClaims{Subject: v.uid.String(), IdentityID: v.uid.String()}, nil
}

type allowPerms struct{ uid uuid.UUID }

func (p allowPerms) GetUserPermissions(context.Context, string) (domain.Result[application.UserPermissions], error) {
	return domain.Success(application.UserPermissions{
		UserID:      p.uid,
		Permissions: map[string]struct{}{"catalog:modify": {}},
	}), nil
}
func (p allowPerms) GetOrProvisionExternalUser(context.Context, application.ExternalIdentity) (domain.Result[application.UserPermissions], error) {
	return p.GetUserPermissions(context.Background(), "")
}

func TestCatalogEndpointsUnexpectedErrorAndNotFoundPaths(t *testing.T) {
	uid := uuid.New()
	guard := presentation.NewGuard(allowVerifier{uid}, allowPerms{uid}, noopCache{}, false)

	// 500 error paths across all 9 routes
	svcErr := catapp.NewService(failingCatalogStore{err: errors.New("boom")}, noopClock{}, noopBus{})
	mux := http.NewServeMux()
	catpres.NewEndpoints(svcErr, guard).MapRoutes(mux)

	reqs := []struct {
		method, path, body string
	}{
		{http.MethodGet, "/api/catalog/categories", ""},
		{http.MethodPost, "/api/catalog/categories", `{"slug":"cat-1","name":"Cat 1"}`},
		{http.MethodGet, "/api/catalog/products", ""},
		{http.MethodGet, "/api/catalog/products/" + uid.String(), ""},
		{http.MethodPost, "/api/catalog/products", `{"categoryId":"` + uid.String() + `","sku":"SKU-1","name":"N","unitPrice":10,"weightGrams":10}`},
		{http.MethodPost, "/api/catalog/products/" + uid.String() + "/publish", ""},
		{http.MethodPut, "/api/catalog/products/" + uid.String(), `{"name":"N","weightGrams":10}`},
		{http.MethodPut, "/api/catalog/products/" + uid.String() + "/price", `{"unitPrice":20}`},
		{http.MethodPost, "/api/catalog/products/" + uid.String() + "/discontinue", ""},
	}
	for _, tc := range reqs {
		req := httptest.NewRequest(tc.method, tc.path, strings.NewReader(tc.body))
		req.Header.Set("Authorization", "Bearer ok")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, req)
		if w.Code != http.StatusInternalServerError {
			t.Fatalf("%s %s expected 500, got %d", tc.method, tc.path, w.Code)
		}
	}

	// 404 failure paths on update/price/discontinue
	svcNF := catapp.NewService(failingCatalogStore{err: nil}, noopClock{}, noopBus{})
	muxNF := http.NewServeMux()
	catpres.NewEndpoints(svcNF, guard).MapRoutes(muxNF)
	for _, tc := range []struct{ method, path, body string }{
		{http.MethodPut, "/api/catalog/products/" + uid.String(), `{"name":"N","weightGrams":10}`},
		{http.MethodPut, "/api/catalog/products/" + uid.String() + "/price", `{"unitPrice":20}`},
		{http.MethodPost, "/api/catalog/products/" + uid.String() + "/discontinue", ""},
	} {
		req := httptest.NewRequest(tc.method, tc.path, strings.NewReader(tc.body))
		req.Header.Set("Authorization", "Bearer ok")
		w := httptest.NewRecorder()
		muxNF.ServeHTTP(w, req)
		if w.Code != http.StatusNotFound {
			t.Fatalf("%s %s expected 404, got %d", tc.method, tc.path, w.Code)
		}
	}
}
