package application_test

import (
	"context"
	"errors"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/publicapi"
	invie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/integrationevents"
	ordapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application"
	orddomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/domain"
	shpie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/integrationevents"
	usersie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/integrationevents"
)

type fixedClock struct{ t time.Time }

func (c fixedClock) NowUTC() time.Time { return c.t }

type noopBus struct{}

func (noopBus) Publish(context.Context, application.IntegrationEvent) error { return nil }

type fakeCatalogAPI struct {
	snaps map[uuid.UUID]publicapi.ProductSnapshot
	err   error
}

func (f fakeCatalogAPI) GetActiveProductsByIDs(context.Context, []uuid.UUID) (map[uuid.UUID]publicapi.ProductSnapshot, error) {
	return f.snaps, f.err
}

type fakeOrdersStore struct {
	getCustErr, upsertCustErr, getOrdErr, insOrdErr, saveOrdErr error
	qOrdErr, qOrdsErr, qOvErr                                   error
	cust                                                        *orddomain.Customer
	ord                                                         *orddomain.Order
}

func (s *fakeOrdersStore) GetCustomerByID(context.Context, uuid.UUID) (*orddomain.Customer, error) {
	return s.cust, s.getCustErr
}
func (s *fakeOrdersStore) UpsertCustomer(context.Context, *orddomain.Customer) error {
	return s.upsertCustErr
}
func (s *fakeOrdersStore) GetOrderByID(context.Context, uuid.UUID) (*orddomain.Order, error) {
	return s.ord, s.getOrdErr
}
func (s *fakeOrdersStore) InsertOrderWithOptionalCustomer(context.Context, *orddomain.Customer, *orddomain.Order) error {
	return s.insOrdErr
}
func (s *fakeOrdersStore) SaveOrder(context.Context, *orddomain.Order) error { return s.saveOrdErr }
func (s *fakeOrdersStore) QueryOrderByID(context.Context, uuid.UUID) (*ordapp.OrderResponse, error) {
	return nil, s.qOrdErr
}
func (s *fakeOrdersStore) QueryOrders(context.Context, *uuid.UUID, string, int, int) (application.PagedList[ordapp.OrderResponse], error) {
	return application.PagedList[ordapp.OrderResponse]{}, s.qOrdsErr
}
func (s *fakeOrdersStore) QueryOrdersOverview(context.Context, *uuid.UUID) (ordapp.OrdersOverviewResponse, error) {
	return ordapp.OrdersOverviewResponse{}, s.qOvErr
}

func TestOrdersServiceValidationErrorAndInboundBranches(t *testing.T) {
	ctx := context.Background()
	now := time.Now().UTC()
	boom := errors.New("db err")
	cid := uuid.New()
	pid := uuid.New()

	st := &fakeOrdersStore{}
	cat := fakeCatalogAPI{snaps: map[uuid.UUID]publicapi.ProductSnapshot{
		pid: {ProductID: pid, SKU: "S1", Name: "P1", UnitPrice: 10, Currency: ""},
	}}
	svc := ordapp.NewService(st, cat, fixedClock{now}, noopBus{})

	// PlaceOrder: item validation, getCustErr, missing customer + empty fallback email, catalog error, insert error, default currency USD
	if r, _ := svc.PlaceOrder(ctx, ordapp.PlaceOrderCommand{
		CustomerID: uuid.Nil, ShippingStreet: "", ShippingCity: "", ShippingCountry: "", ShippingPostalCode: "",
		Items: []ordapp.PlaceOrderLineRequest{{ProductID: uuid.Nil, Quantity: 0}},
	}); r.IsSuccess() {
		t.Fatal("expected PlaceOrder validation failure")
	}

	validCmd := ordapp.PlaceOrderCommand{
		CustomerID: cid, ShippingStreet: "S", ShippingCity: "C", ShippingCountry: "US", ShippingPostalCode: "1",
		Items: []ordapp.PlaceOrderLineRequest{{ProductID: pid, Quantity: 1}},
	}
	st.getCustErr = boom
	if _, err := svc.PlaceOrder(ctx, validCmd); !errors.Is(err, boom) {
		t.Fatal("expected getCustErr")
	}
	st.getCustErr = nil
	if r, _ := svc.PlaceOrder(ctx, validCmd); r.IsSuccess() {
		t.Fatal("expected ErrCustomerNotFound when fallback email empty")
	}

	// Fallback customer with explicit recipient name + catalog error + insert error + empty currency default USD
	validCmd.FallbackEmail = "fb@orbit.io"
	validCmd.RecipientName = "Recipient"
	svcCatErr := ordapp.NewService(st, fakeCatalogAPI{err: boom}, fixedClock{now}, noopBus{})
	if _, err := svcCatErr.PlaceOrder(ctx, validCmd); !errors.Is(err, boom) {
		t.Fatal("expected catalog API error")
	}
	st.insOrdErr = boom
	if _, err := svc.PlaceOrder(ctx, validCmd); !errors.Is(err, boom) {
		t.Fatal("expected insOrdErr")
	}
	st.insOrdErr = nil

	// CancelOrder: validation, getOrdErr, saveOrdErr
	if r, _ := svc.CancelOrder(ctx, uuid.Nil, strings.Repeat("x", 501), nil); r.IsSuccess() {
		t.Fatal("expected cancel validation failure")
	}
	st.getOrdErr = boom
	if _, err := svc.CancelOrder(ctx, uuid.New(), "r", nil); !errors.Is(err, boom) {
		t.Fatal("expected getOrdErr")
	}
	st.getOrdErr = nil
	st.ord = orddomain.CreateOrder(cid, "C", "R", "e@o.io", "S", "C", "US", "1", "USD", []orddomain.OrderLineSnapshot{{ProductID: pid, SKU: "S", ProductName: "P", Quantity: 1, UnitPrice: 10}}, now).Value()
	st.saveOrdErr = boom
	if _, err := svc.CancelOrder(ctx, st.ord.ID, "r", nil); !errors.Is(err, boom) {
		t.Fatal("expected saveOrdErr")
	}
	st.saveOrdErr = nil

	// Queries: errors + page clamping
	st.qOrdErr = boom
	if _, err := svc.GetOrderByID(ctx, uuid.New(), nil); !errors.Is(err, boom) {
		t.Fatal("expected qOrdErr")
	}
	st.qOrdsErr = boom
	if _, err := svc.GetOrders(ctx, nil, "", 0, 0); !errors.Is(err, boom) {
		t.Fatal("expected qOrdsErr")
	}
	st.qOrdsErr = nil
	if r, err := svc.GetOrders(ctx, nil, "", 1, 500); err != nil || r.IsFailure() {
		t.Fatal("expected GetOrders clamped pageSize to succeed")
	}
	st.qOvErr = boom
	if _, err := svc.GetOrdersOverview(ctx, nil); !errors.Is(err, boom) {
		t.Fatal("expected qOvErr")
	}

	// Inbound integration event edge branches
	st.getCustErr = boom
	if err := svc.OnUserRegistered(ctx, usersie.UserRegisteredIntegrationEvent{UserID: cid}); !errors.Is(err, boom) {
		t.Fatal("expected getCustErr on OnUserRegistered")
	}
	if err := svc.OnUserProfileUpdated(ctx, usersie.UserProfileUpdatedIntegrationEvent{UserID: cid}); !errors.Is(err, boom) {
		t.Fatal("expected getCustErr on OnUserProfileUpdated")
	}
	st.getCustErr = nil
	st.cust = orddomain.CreateCustomer(cid, "e@o.io", "Old", "Name", now)
	if err := svc.OnUserRegistered(ctx, usersie.UserRegisteredIntegrationEvent{UserID: cid, FirstName: "New", LastName: "Name"}); err != nil {
		t.Fatalf("OnUserRegistered update existing failed: %v", err)
	}
	st.cust = nil
	if err := svc.OnUserProfileUpdated(ctx, usersie.UserProfileUpdatedIntegrationEvent{UserID: cid}); err != nil {
		t.Fatalf("OnUserProfileUpdated missing customer should no-op, got %v", err)
	}

	st.ord = nil
	if err := svc.OnOrderStockReserved(ctx, invie.OrderStockReservedIntegrationEvent{OrderID: uuid.New()}); err != nil {
		t.Fatal("expected nil order no-op")
	}
	if err := svc.OnOrderStockRejected(ctx, invie.OrderStockRejectedIntegrationEvent{OrderID: uuid.New()}); err != nil {
		t.Fatal("expected nil order no-op")
	}
	if err := svc.OnShipmentDispatched(ctx, shpie.ShipmentDispatchedIntegrationEvent{OrderID: uuid.New()}); err != nil {
		t.Fatal("expected nil order no-op")
	}
	if err := svc.OnShipmentDelivered(ctx, shpie.ShipmentDeliveredIntegrationEvent{OrderID: uuid.New()}); err != nil {
		t.Fatal("expected nil order no-op")
	}
}
