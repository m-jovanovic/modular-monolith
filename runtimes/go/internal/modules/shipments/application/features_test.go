package application_test

import (
	"context"
	"errors"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	invie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/integrationevents"
	ordie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/integrationevents"
	shpapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/application"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
)

type fixedClock struct{ t time.Time }

func (c fixedClock) NowUTC() time.Time { return c.t }

type noopBus struct{}

func (noopBus) Publish(context.Context, application.IntegrationEvent) error { return nil }

type fakeShipmentsStore struct {
	getByIDErr, getByOrdErr, insErr, saveErr, qListErr, qByIDErr error
	sh                                                           *shpdomain.Shipment
}

func (s *fakeShipmentsStore) GetByID(context.Context, uuid.UUID) (*shpdomain.Shipment, error) {
	return s.sh, s.getByIDErr
}
func (s *fakeShipmentsStore) GetByOrderID(context.Context, uuid.UUID) (*shpdomain.Shipment, error) {
	return s.sh, s.getByOrdErr
}
func (s *fakeShipmentsStore) InsertShipment(context.Context, *shpdomain.Shipment) error {
	return s.insErr
}
func (s *fakeShipmentsStore) SaveShipment(context.Context, *shpdomain.Shipment) error {
	return s.saveErr
}
func (s *fakeShipmentsStore) QueryShipments(context.Context, string, *uuid.UUID) ([]shpapp.ShipmentResponse, error) {
	return nil, s.qListErr
}
func (s *fakeShipmentsStore) QueryShipmentByID(context.Context, uuid.UUID, *uuid.UUID) (*shpapp.ShipmentResponse, error) {
	return nil, s.qByIDErr
}

func TestShipmentsServiceValidationErrorAndInboundBranches(t *testing.T) {
	ctx := context.Background()
	now := time.Now().UTC()
	boom := errors.New("db err")
	st := &fakeShipmentsStore{}
	svc := shpapp.NewService(st, fixedClock{now}, noopBus{})

	// StartPicking
	if r, _ := svc.StartPicking(ctx, uuid.Nil); r.IsSuccess() {
		t.Fatal("expected nil shipmentId validation failure")
	}
	st.getByIDErr = boom
	if _, err := svc.StartPicking(ctx, uuid.New()); !errors.Is(err, boom) {
		t.Fatal("expected getByIDErr")
	}
	st.getByIDErr = nil
	if r, _ := svc.StartPicking(ctx, uuid.New()); r.IsSuccess() {
		t.Fatal("expected not found")
	}
	st.sh = shpdomain.CreateShipment(uuid.New(), "ORB-1", "R", "S", "C", "US", "1", nil, now)
	st.saveErr = boom
	if _, err := svc.StartPicking(ctx, st.sh.ID); !errors.Is(err, boom) {
		t.Fatal("expected saveErr")
	}
	st.saveErr = nil

	// MarkPacked
	if r, _ := svc.MarkPacked(ctx, uuid.Nil); r.IsSuccess() {
		t.Fatal("expected nil shipmentId validation failure")
	}
	st.getByIDErr = boom
	if _, err := svc.MarkPacked(ctx, uuid.New()); !errors.Is(err, boom) {
		t.Fatal("expected getByIDErr")
	}
	st.getByIDErr = nil
	st.sh = nil
	if r, _ := svc.MarkPacked(ctx, uuid.New()); r.IsSuccess() {
		t.Fatal("expected not found")
	}
	st.sh = shpdomain.CreateShipment(uuid.New(), "ORB-1", "R", "S", "C", "US", "1", nil, now)
	st.sh.Status = shpdomain.ShipmentStatusDispatched
	if r, _ := svc.MarkPacked(ctx, st.sh.ID); r.IsSuccess() {
		t.Fatal("expected invalid transition")
	}
	st.sh.Status = shpdomain.ShipmentStatusPending
	st.saveErr = boom
	if _, err := svc.MarkPacked(ctx, st.sh.ID); !errors.Is(err, boom) {
		t.Fatal("expected saveErr")
	}
	st.saveErr = nil

	// Dispatch
	longTrk := strings.Repeat("T", 81)
	if r, _ := svc.Dispatch(ctx, uuid.Nil, "", &longTrk); r.IsSuccess() {
		t.Fatal("expected dispatch validation failure")
	}
	st.getByIDErr = boom
	if _, err := svc.Dispatch(ctx, uuid.New(), "DHL", nil); !errors.Is(err, boom) {
		t.Fatal("expected getByIDErr")
	}
	st.getByIDErr = nil
	st.sh = nil
	if r, _ := svc.Dispatch(ctx, uuid.New(), "DHL", nil); r.IsSuccess() {
		t.Fatal("expected not found")
	}
	st.sh = shpdomain.CreateShipment(uuid.New(), "ORB-1", "R", "S", "C", "US", "1", nil, now)
	st.sh.Status = shpdomain.ShipmentStatusDelivered
	if r, _ := svc.Dispatch(ctx, st.sh.ID, "DHL", nil); r.IsSuccess() {
		t.Fatal("expected invalid transition")
	}
	st.sh.Status = shpdomain.ShipmentStatusPacked
	st.saveErr = boom
	if _, err := svc.Dispatch(ctx, st.sh.ID, "DHL", nil); !errors.Is(err, boom) {
		t.Fatal("expected saveErr")
	}
	st.saveErr = nil

	// ConfirmDelivery
	if r, _ := svc.ConfirmDelivery(ctx, uuid.Nil); r.IsSuccess() {
		t.Fatal("expected validation failure")
	}
	st.getByIDErr = boom
	if _, err := svc.ConfirmDelivery(ctx, uuid.New()); !errors.Is(err, boom) {
		t.Fatal("expected getByIDErr")
	}
	st.getByIDErr = nil
	st.sh = nil
	if r, _ := svc.ConfirmDelivery(ctx, uuid.New()); r.IsSuccess() {
		t.Fatal("expected not found")
	}
	st.sh = shpdomain.CreateShipment(uuid.New(), "ORB-1", "R", "S", "C", "US", "1", nil, now)
	if r, _ := svc.ConfirmDelivery(ctx, st.sh.ID); r.IsSuccess() {
		t.Fatal("expected invalid transition from Pending")
	}
	st.sh.Status = shpdomain.ShipmentStatusDispatched
	st.saveErr = boom
	if _, err := svc.ConfirmDelivery(ctx, st.sh.ID); !errors.Is(err, boom) {
		t.Fatal("expected saveErr")
	}
	st.saveErr = nil

	// Queries
	st.qListErr = boom
	if _, err := svc.GetShipments(ctx, "", nil); !errors.Is(err, boom) {
		t.Fatal("expected qListErr")
	}
	st.qListErr = nil
	if r, err := svc.GetShipments(ctx, "", nil); err != nil || r.Value() == nil {
		t.Fatal("expected non-nil empty shipments slice")
	}
	st.qByIDErr = boom
	if _, err := svc.GetShipmentByID(ctx, uuid.New(), nil); !errors.Is(err, boom) {
		t.Fatal("expected qByIDErr")
	}

	// Inbound integration event edge branches
	st.sh = shpdomain.CreateShipment(uuid.New(), "ORB-1", "R", "S", "C", "US", "1", nil, now)
	if err := svc.OnOrderStockReserved(ctx, invie.OrderStockReservedIntegrationEvent{OrderID: st.sh.OrderID}); err != nil {
		t.Fatal("expected existing shipment no-op")
	}
	st.sh.Status = shpdomain.ShipmentStatusDispatched
	if err := svc.OnOrderCancelled(ctx, ordie.OrderCancelledIntegrationEvent{OrderID: st.sh.OrderID}); err != nil {
		t.Fatal("expected dispatched shipment cancel to no-op")
	}
	st.sh = nil
	if err := svc.OnOrderCancelled(ctx, ordie.OrderCancelledIntegrationEvent{OrderID: uuid.New()}); err != nil {
		t.Fatal("expected missing shipment cancel to no-op")
	}
}
