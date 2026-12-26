package inventory_test

import (
	"context"
	catcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/contracts"
	"net/http"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/tests/moduletest"
)

func TestInventoryEndpointsReturn500WhenTheDatabaseFails(t *testing.T) {
	uid := uuid.New()
	mod := inventory.New(moduletest.ClosedPool(t), common.Clock(common.SystemClock), moduletest.NewBus(), eventbus.NewSubscriptions(), nil, moduletest.Outbox, false)
	srv := moduletest.NewServer(t, uid, "inventory:read", "inventory:modify")
	mod.MapEndpoints(srv.Router, srv.Guard)
	id := uid.String()
	srv.ExpectStatus(t, http.StatusInternalServerError, []moduletest.Route{
		{http.MethodGet, "/api/inventory/purchase-orders", ""},
		{http.MethodPost, "/api/inventory/purchase-orders", `{"productId":"` + id + `","supplier":"Acme","quantity":5}`},
		{http.MethodPost, "/api/inventory/purchase-orders/" + id + "/receive", `{"quantity":5,"receiptReference":"R-1"}`},
		{http.MethodPost, "/api/inventory/purchase-orders/" + id + "/cancel", ""},
		{http.MethodGet, "/api/inventory/stock", ""},
		{http.MethodGet, "/api/inventory/stock?lowStockOnly=true", ""},
		{http.MethodGet, "/api/inventory/stock/" + id, ""},
		{http.MethodPost, "/api/inventory/stock/" + id + "/restock", `{"quantity":5,"reference":"R-2"}`},
		{http.MethodPut, "/api/inventory/stock/" + id + "/adjust", `{"quantityDelta":-1,"reason":"damaged"}`},
		{http.MethodGet, "/api/inventory/movements", ""},
		{http.MethodGet, "/api/inventory/movements?productId=" + id + "&limit=5", ""},
	})
	srv.ExpectStatus(t, http.StatusBadRequest, []moduletest.Route{
		{http.MethodPost, "/api/inventory/stock/" + id + "/restock", `{"quantity":0}`},
		{http.MethodPost, "/api/inventory/stock/" + id + "/restock", `{"quantity":2147483648}`},
		{http.MethodPut, "/api/inventory/stock/" + id + "/adjust", `{"quantityDelta":-2147483649,"reason":"count"}`},
		{http.MethodPut, "/api/inventory/stock/" + id + "/adjust", `{"reorderThreshold":2147483648,"reason":"count"}`},
		{http.MethodPost, "/api/inventory/purchase-orders", `{bad`},
	})
	srv.ExpectStatus(t, http.StatusNotFound, []moduletest.Route{
		{http.MethodGet, "/api/inventory/stock/not-a-uuid", ""},
	})
}

// With a real, empty database every command answers 404.
func TestInventoryEndpointsAgainstAnEmptyDatabase(t *testing.T) {
	pool := moduletest.IsolatedDatabase(t, "inventory")
	if err := inventory.Migrate(context.Background(), pool); err != nil {
		t.Fatal(err)
	}
	uid := uuid.New()
	mod := inventory.New(pool, common.Clock(common.SystemClock), moduletest.NewBus(), eventbus.NewSubscriptions(), nil, moduletest.Outbox, false)
	srv := moduletest.NewServer(t, uid, "inventory:read", "inventory:modify")
	mod.MapEndpoints(srv.Router, srv.Guard)
	id := uuid.New().String()
	srv.ExpectStatus(t, http.StatusNotFound, []moduletest.Route{
		{http.MethodPost, "/api/inventory/purchase-orders/" + id + "/receive", `{"quantity":5,"receiptReference":"R-1"}`},
		{http.MethodPost, "/api/inventory/stock/" + id + "/restock", `{"quantity":5,"reference":"R-2"}`},
		{http.MethodPut, "/api/inventory/stock/" + id + "/adjust", `{"quantityDelta":-1,"reason":"damaged"}`},
	})
}

func TestFirstDeliveryUsesConfiguredOpeningStock(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	pool := moduletest.IsolatedDatabase(t, "opening_stock")
	if err := inventory.Migrate(ctx, pool); err != nil {
		t.Fatal(err)
	}
	for _, demo := range []bool{true, false} {
		subs := eventbus.NewSubscriptions()
		bus := eventbus.NewInMemoryBus(subs, eventbus.NewDispatcher(eventbus.Options{}, nil), nil)
		inventory.New(pool, common.Clock(common.SystemClock), bus, subs, nil, moduletest.Outbox, demo)
		bus.Start(ctx)
		product := catcontracts.ProductPublishedIntegrationEvent{
			ID: uuid.New(), ProductID: uuid.New(), OccurredAtUTC: time.Now().UTC(),
			Name: "First delivery", SKU: "SRV-BLADE-X2",
		}
		want := 18
		if !demo {
			product.SKU = "GPU-MOD-H200"
			want = 0
		}
		if err := bus.Publish(ctx, product); err != nil {
			t.Fatal(err)
		}
		var got int
		if err := pool.QueryRow(ctx, "SELECT quantity_on_hand FROM inventory.stock_items WHERE product_id = $1", product.ProductID).Scan(&got); err != nil || got != want {
			t.Fatalf("demo=%t: first delivery provisioned %d, want %d (%v)", demo, got, want, err)
		}
	}
}
