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
	shpapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
	shppres "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/presentation"
)

type failingShipmentsStore struct{ err error }

func (f failingShipmentsStore) GetByID(context.Context, uuid.UUID) (*shpdomain.Shipment, error) {
	return nil, f.err
}
func (f failingShipmentsStore) GetByOrderID(context.Context, uuid.UUID) (*shpdomain.Shipment, error) {
	return nil, f.err
}
func (f failingShipmentsStore) InsertShipment(context.Context, *shpdomain.Shipment) error {
	return f.err
}
func (f failingShipmentsStore) SaveShipment(context.Context, *shpdomain.Shipment) error { return f.err }
func (f failingShipmentsStore) QueryShipments(context.Context, string, *uuid.UUID) ([]shpapp.ShipmentResponse, error) {
	return nil, f.err
}
func (f failingShipmentsStore) QueryShipmentByID(context.Context, uuid.UUID, *uuid.UUID) (*shpapp.ShipmentResponse, error) {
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
		Permissions: map[string]struct{}{"shipments:read": {}, "shipments:manage": {}},
	}), nil
}
func (p allowPerms) GetOrProvisionExternalUser(context.Context, application.ExternalIdentity) (domain.Result[application.UserPermissions], error) {
	return p.GetUserPermissions(context.Background(), "")
}

func TestShipmentsEndpointsUnexpectedErrorAndNotFoundPaths(t *testing.T) {
	uid := uuid.New()
	guard := presentation.NewGuard(allowVerifier{uid}, allowPerms{uid}, noopCache{}, false)

	// 500 paths
	svcErr := shpapp.NewService(failingShipmentsStore{err: errors.New("boom")}, noopClock{}, noopBus{})
	mux := http.NewServeMux()
	shppres.NewEndpoints(svcErr, guard).MapRoutes(mux)

	reqs := []struct{ method, path, body string }{
		{http.MethodGet, "/api/shipments", ""},
		{http.MethodGet, "/api/shipments/" + uid.String(), ""},
		{http.MethodPost, "/api/shipments/" + uid.String() + "/start-picking", ""},
		{http.MethodPost, "/api/shipments/" + uid.String() + "/pack", ""},
		{http.MethodPost, "/api/shipments/" + uid.String() + "/dispatch", `{"carrier":"DHL"}`},
		{http.MethodPost, "/api/shipments/" + uid.String() + "/deliver", ""},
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

	// 404 paths on pack / deliver
	svcNF := shpapp.NewService(failingShipmentsStore{err: nil}, noopClock{}, noopBus{})
	muxNF := http.NewServeMux()
	shppres.NewEndpoints(svcNF, guard).MapRoutes(muxNF)
	for _, path := range []string{"/api/shipments/" + uid.String() + "/pack", "/api/shipments/" + uid.String() + "/deliver"} {
		req := httptest.NewRequest(http.MethodPost, path, nil)
		req.Header.Set("Authorization", "Bearer ok")
		w := httptest.NewRecorder()
		muxNF.ServeHTTP(w, req)
		if w.Code != http.StatusNotFound {
			t.Fatalf("POST %s expected 404, got %d", path, w.Code)
		}
	}
}
