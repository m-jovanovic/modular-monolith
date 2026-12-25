package shipments_test

import (
	"context"
	"net/http"
	"testing"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/tests/moduletest"
)

func TestShipmentsEndpointsReturn500WhenTheDatabaseFails(t *testing.T) {
	uid := uuid.New()
	mod := shipments.New(moduletest.ClosedPool(t), common.Clock(common.SystemClock), moduletest.NewBus(), eventbus.NewSubscriptions(), nil, moduletest.Outbox)
	srv := moduletest.NewServer(t, uid, "shipments:read", "shipments:manage")
	mod.MapEndpoints(srv.Router, srv.Guard)
	id := uid.String()
	srv.ExpectStatus(t, http.StatusInternalServerError, []moduletest.Route{
		{http.MethodGet, "/api/shipments", ""},
		{http.MethodGet, "/api/shipments/" + id, ""},
		{http.MethodPost, "/api/shipments/" + id + "/start-picking", ""},
		{http.MethodPost, "/api/shipments/" + id + "/pack", ""},
		{http.MethodPost, "/api/shipments/" + id + "/dispatch", `{"carrier":"DHL"}`},
		{http.MethodPost, "/api/shipments/" + id + "/deliver", ""},
	})
	srv.ExpectStatus(t, http.StatusBadRequest, []moduletest.Route{
		{http.MethodPost, "/api/shipments/" + id + "/dispatch", `{"carrier":""}`},
		{http.MethodPost, "/api/shipments/" + id + "/dispatch", `{bad`},
	})
	srv.ExpectStatus(t, http.StatusNotFound, []moduletest.Route{
		{http.MethodPost, "/api/shipments/not-a-uuid/pack", ""},
	})
}

// With a real, empty database every command answers 404.
func TestShipmentsEndpointsAgainstAnEmptyDatabase(t *testing.T) {
	pool := moduletest.IsolatedDatabase(t, "shipments")
	if err := shipments.Migrate(context.Background(), pool); err != nil {
		t.Fatal(err)
	}
	uid := uuid.New()
	mod := shipments.New(pool, common.Clock(common.SystemClock), moduletest.NewBus(), eventbus.NewSubscriptions(), nil, moduletest.Outbox)
	srv := moduletest.NewServer(t, uid, "shipments:read", "shipments:manage")
	mod.MapEndpoints(srv.Router, srv.Guard)
	id := uuid.New().String()
	srv.ExpectStatus(t, http.StatusNotFound, []moduletest.Route{
		{http.MethodPost, "/api/shipments/" + id + "/start-picking", ""},
		{http.MethodPost, "/api/shipments/" + id + "/pack", ""},
		{http.MethodPost, "/api/shipments/" + id + "/dispatch", `{"carrier":"DHL"}`},
		{http.MethodPost, "/api/shipments/" + id + "/deliver", ""},
	})
}
