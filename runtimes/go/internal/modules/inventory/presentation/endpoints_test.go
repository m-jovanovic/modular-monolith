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
	invapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
	invpres "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/presentation"
)

type failingInvStore struct {
	invapp.PurchaseOrderStore
	err error
}

func (f failingInvStore) GetByProductID(context.Context, uuid.UUID) (*invdomain.StockItem, error) {
	return nil, f.err
}
func (f failingInvStore) InsertProvisionedStock(context.Context, *invdomain.StockItem, *invdomain.StockMovement) error {
	return f.err
}
func (f failingInvStore) SaveStockMutation(context.Context, *invdomain.StockItem, *invdomain.StockMovement) error {
	return f.err
}
func (f failingInvStore) ExecuteInTx(ctx context.Context, fn func(context.Context) error) error {
	return fn(ctx)
}
func (f failingInvStore) GetReservationByOrderID(context.Context, uuid.UUID) (*invdomain.StockReservation, error) {
	return nil, f.err
}
func (f failingInvStore) GetByProductIDsForUpdate(context.Context, []uuid.UUID) (map[uuid.UUID]*invdomain.StockItem, error) {
	return nil, f.err
}
func (f failingInvStore) SaveReservationBatch(context.Context, []*invdomain.StockItem, []invdomain.StockMovement, *invdomain.StockReservation, bool) error {
	return f.err
}
func (f failingInvStore) QueryStockItems(context.Context, bool) ([]invapp.StockItemResponse, error) {
	return nil, f.err
}
func (f failingInvStore) QueryStockByProductID(context.Context, uuid.UUID) (*invapp.StockItemResponse, error) {
	return nil, f.err
}
func (f failingInvStore) QueryStockMovements(context.Context, *uuid.UUID, int) ([]invapp.StockMovementResponse, error) {
	return nil, f.err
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
		Permissions: map[string]struct{}{"inventory:read": {}, "inventory:modify": {}},
	}), nil
}
func (p allowPerms) GetOrProvisionExternalUser(context.Context, application.ExternalIdentity) (domain.Result[application.UserPermissions], error) {
	return p.GetUserPermissions(context.Background(), "")
}

func TestInventoryEndpointsUnexpectedErrorPaths(t *testing.T) {
	uid := uuid.New()
	svc := invapp.NewService(failingInvStore{err: errors.New("boom")}, noopClock{}, noopBus{})
	guard := presentation.NewGuard(allowVerifier{uid}, allowPerms{uid}, noopCache{}, false)
	mux := http.NewServeMux()
	invpres.NewEndpoints(svc, guard).MapRoutes(mux)

	reqs := []struct{ method, path, body string }{
		{http.MethodGet, "/api/inventory/stock", ""},
		{http.MethodGet, "/api/inventory/stock/" + uid.String(), ""},
		{http.MethodPost, "/api/inventory/stock/" + uid.String() + "/restock", `{"quantity":5,"reference":"r"}`},
		{http.MethodPut, "/api/inventory/stock/" + uid.String() + "/adjust", `{"quantityDelta":1,"reason":"r"}`},
		{http.MethodGet, "/api/inventory/movements?limit=10", ""},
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
