package orders_test

import (
	"context"
	"net/http"
	"strings"
	"testing"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/eventbus"
	catcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/contracts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/tests/moduletest"
)

type noCatalog struct{}

func (noCatalog) GetActiveProductsByIDs(context.Context, []uuid.UUID) (map[uuid.UUID]catcontracts.ProductSnapshot, error) {
	return map[uuid.UUID]catcontracts.ProductSnapshot{}, nil
}

func TestOrdersEndpointsReturn500WhenTheDatabaseFails(t *testing.T) {
	uid := uuid.New()
	mod := orders.New(moduletest.ClosedPool(t), noCatalog{}, common.Clock(common.SystemClock), moduletest.NewBus(), eventbus.NewSubscriptions(), nil, moduletest.Outbox)
	srv := moduletest.NewServer(t, uid, "orders:read", "orders:create", "orders:manage")
	mod.MapEndpoints(srv.Router, srv.Guard)
	id := uid.String()
	order := `{"shippingStreet":"1 Main","shippingCity":"Oslo","shippingCountry":"NO","shippingPostalCode":"0150","items":[{"productId":"` + id + `","quantity":1}]}`
	srv.ExpectStatus(t, http.StatusInternalServerError, []moduletest.Route{
		{http.MethodPost, "/api/orders", order},
		{http.MethodGet, "/api/orders", ""},
		{http.MethodGet, "/api/orders?mineOnly=true&page=2&pageSize=500&status=Confirmed", ""},
		{http.MethodGet, "/api/orders/overview", ""},
		{http.MethodGet, "/api/orders/" + id, ""},
		{http.MethodPost, "/api/orders/" + id + "/cancel", `{"reason":"changed my mind"}`},
	})
	srv.ExpectStatus(t, http.StatusBadRequest, []moduletest.Route{
		{http.MethodPost, "/api/orders", `{"items":[]}`},
		{http.MethodPost, "/api/orders", `{bad`},
		{http.MethodPost, "/api/orders/" + id + "/cancel", `{"reason":"` + strings.Repeat("x", 501) + `"}`},
	})
}
