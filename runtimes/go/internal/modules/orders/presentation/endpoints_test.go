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
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/publicapi"
	ordapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application"
	orddomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/domain"
	ordpres "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/presentation"
)

type failingOrdersStore struct{ err error }

func (f failingOrdersStore) GetCustomerByID(context.Context, uuid.UUID) (*orddomain.Customer, error) {
	return nil, f.err
}
func (f failingOrdersStore) UpsertCustomer(context.Context, *orddomain.Customer) error { return f.err }
func (f failingOrdersStore) GetOrderByID(context.Context, uuid.UUID) (*orddomain.Order, error) {
	return nil, f.err
}
func (f failingOrdersStore) InsertOrderWithOptionalCustomer(context.Context, *orddomain.Customer, *orddomain.Order) error {
	return f.err
}
func (f failingOrdersStore) SaveOrder(context.Context, *orddomain.Order) error { return f.err }
func (f failingOrdersStore) QueryOrderByID(context.Context, uuid.UUID) (*ordapp.OrderResponse, error) {
	return nil, f.err
}
func (f failingOrdersStore) QueryOrders(context.Context, *uuid.UUID, string, int, int) (application.PagedList[ordapp.OrderResponse], error) {
	return application.PagedList[ordapp.OrderResponse]{}, f.err
}
func (f failingOrdersStore) QueryOrdersOverview(context.Context, *uuid.UUID) (ordapp.OrdersOverviewResponse, error) {
	return ordapp.OrdersOverviewResponse{}, f.err
}

type noopCatAPI struct{}

func (noopCatAPI) GetActiveProductsByIDs(context.Context, []uuid.UUID) (map[uuid.UUID]publicapi.ProductSnapshot, error) {
	return nil, nil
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
	return application.TokenClaims{Subject: v.uid.String(), IdentityID: v.uid.String(), Email: "b@o.io"}, nil
}

type allowPerms struct{ uid uuid.UUID }

func (p allowPerms) GetUserPermissions(context.Context, string) (domain.Result[application.UserPermissions], error) {
	return domain.Success(application.UserPermissions{
		UserID:      p.uid,
		Permissions: map[string]struct{}{"orders:read": {}, "orders:create": {}, "orders:manage": {}},
	}), nil
}
func (p allowPerms) GetOrProvisionExternalUser(context.Context, application.ExternalIdentity) (domain.Result[application.UserPermissions], error) {
	return p.GetUserPermissions(context.Background(), "")
}

func TestOrdersEndpointsUnexpectedErrorPaths(t *testing.T) {
	uid := uuid.New()
	svc := ordapp.NewService(failingOrdersStore{err: errors.New("boom")}, noopCatAPI{}, noopClock{}, noopBus{})
	guard := presentation.NewGuard(allowVerifier{uid}, allowPerms{uid}, noopCache{}, false)
	mux := http.NewServeMux()
	ordpres.NewEndpoints(svc, guard).MapRoutes(mux)

	reqs := []struct{ method, path, body string }{
		{http.MethodPost, "/api/orders", `{"shippingStreet":"1","shippingCity":"C","shippingCountry":"US","shippingPostalCode":"1","items":[{"productId":"` + uid.String() + `","quantity":1}]}`},
		{http.MethodGet, "/api/orders?mineOnly=true", ""},
		{http.MethodGet, "/api/orders/overview", ""},
		{http.MethodGet, "/api/orders/" + uid.String(), ""},
		{http.MethodPost, "/api/orders/" + uid.String() + "/cancel", `{"reason":"test"}`},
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
}
