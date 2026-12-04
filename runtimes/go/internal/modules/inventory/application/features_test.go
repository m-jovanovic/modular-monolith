package application_test

import (
	"context"
	"errors"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	invapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
)

type fixedClock struct{ t time.Time }

func (c fixedClock) NowUTC() time.Time { return c.t }

type noopBus struct{}

func (noopBus) Publish(context.Context, application.IntegrationEvent) error { return nil }

type fakeInvStore struct {
	invapp.PurchaseOrderStore
	getByProdErr, insProvErr, saveMutErr               error
	getResErr, lockErr, saveBatchErr                   error
	qItemsErr, qByProdErr, qMovErr                     error
	existingItem                                       *invdomain.StockItem
	locked                                             map[uuid.UUID]*invdomain.StockItem
	reservation                                        *invdomain.StockReservation
	stockItems                                         []invapp.StockItemResponse
	stockItem                                          *invapp.StockItemResponse
	movements                                          []invapp.StockMovementResponse
}

func (s *fakeInvStore) GetByProductID(context.Context, uuid.UUID) (*invdomain.StockItem, error) {
	return s.existingItem, s.getByProdErr
}
func (s *fakeInvStore) InsertProvisionedStock(context.Context, *invdomain.StockItem, *invdomain.StockMovement) error {
	return s.insProvErr
}
func (s *fakeInvStore) SaveStockMutation(context.Context, *invdomain.StockItem, *invdomain.StockMovement) error {
	return s.saveMutErr
}
func (s *fakeInvStore) ExecuteInTx(ctx context.Context, fn func(context.Context) error) error {
	return fn(ctx)
}
func (s *fakeInvStore) GetReservationByOrderID(context.Context, uuid.UUID) (*invdomain.StockReservation, error) {
	return s.reservation, s.getResErr
}
func (s *fakeInvStore) GetByProductIDsForUpdate(context.Context, []uuid.UUID) (map[uuid.UUID]*invdomain.StockItem, error) {
	return s.locked, s.lockErr
}
func (s *fakeInvStore) SaveReservationBatch(context.Context, []*invdomain.StockItem, []invdomain.StockMovement, *invdomain.StockReservation, bool) error {
	return s.saveBatchErr
}
func (s *fakeInvStore) QueryStockItems(context.Context, bool) ([]invapp.StockItemResponse, error) {
	return s.stockItems, s.qItemsErr
}
func (s *fakeInvStore) QueryStockByProductID(context.Context, uuid.UUID) (*invapp.StockItemResponse, error) {
	return s.stockItem, s.qByProdErr
}
func (s *fakeInvStore) QueryStockMovements(context.Context, *uuid.UUID, int) ([]invapp.StockMovementResponse, error) {
	return s.movements, s.qMovErr
}

func TestInventoryServiceValidationAndErrorBranches(t *testing.T) {
	ctx := context.Background()
	now := time.Now().UTC()
	boom := errors.New("db err")
	pid := uuid.New()
	st := &fakeInvStore{}
	svc := invapp.NewService(st, fixedClock{now}, noopBus{})

	// ProvisionStockItem: error & idempotent already existing
	st.getByProdErr = boom
	if err := svc.ProvisionStockItem(ctx, pid, "SKU", "P", 5, 1); !errors.Is(err, boom) {
		t.Fatal("expected getByProdErr")
	}
	st.getByProdErr = nil
	st.existingItem = &invdomain.StockItem{ProductID: pid}
	if err := svc.ProvisionStockItem(ctx, pid, "SKU", "P", 5, 1); err != nil {
		t.Fatalf("expected idempotent no-op, got %v", err)
	}

	// RestockItem: validation, lockErr, not found, saveMutErr
	if r, _ := svc.RestockItem(ctx, uuid.Nil, 0, strings.Repeat("r", 251)); r.IsSuccess() {
		t.Fatal("expected restock validation failure")
	}
	st.lockErr = boom
	if _, err := svc.RestockItem(ctx, pid, 5, "ref"); !errors.Is(err, boom) {
		t.Fatal("expected lockErr")
	}
	st.lockErr = nil
	st.locked = map[uuid.UUID]*invdomain.StockItem{}
	if r, _ := svc.RestockItem(ctx, pid, 5, "ref"); r.IsSuccess() {
		t.Fatal("expected not found")
	}
	item, _ := invdomain.ProvisionStockItem(pid, "SKU", "P", 5, 1, now)
	st.locked[pid] = item
	st.saveMutErr = boom
	if _, err := svc.RestockItem(ctx, pid, 5, "ref"); !errors.Is(err, boom) {
		t.Fatal("expected saveMutErr")
	}
	st.saveMutErr = nil

	// AdjustStock: validation, lockErr, not found, saveMutErr
	if r, _ := svc.AdjustStock(ctx, uuid.Nil, 1, nil, ""); r.IsSuccess() {
		t.Fatal("expected adjust validation failure")
	}
	st.lockErr = boom
	if _, err := svc.AdjustStock(ctx, pid, 1, nil, "ok"); !errors.Is(err, boom) {
		t.Fatal("expected lockErr")
	}
	st.lockErr = nil
	st.locked = map[uuid.UUID]*invdomain.StockItem{}
	if r, _ := svc.AdjustStock(ctx, pid, 1, nil, "ok"); r.IsSuccess() {
		t.Fatal("expected not found")
	}
	st.locked[pid] = item
	st.saveMutErr = boom
	if _, err := svc.AdjustStock(ctx, pid, 1, nil, "ok"); !errors.Is(err, boom) {
		t.Fatal("expected saveMutErr")
	}
	st.saveMutErr = nil

	// ReserveOrderStock: getResErr, already existing reservation, lockErr, unprovisioned SKU shortage, duplicate product IDs sorted
	oid := uuid.New()
	pid2 := uuid.New()
	lines := []invapp.ReserveOrderStockLine{
		{ProductID: pid2, SKU: "S2", ProductName: "P2", Quantity: 1},
		{ProductID: pid, SKU: "S1", ProductName: "P1", Quantity: 1},
		{ProductID: pid, SKU: "S1", ProductName: "P1", Quantity: 0},
	}
	st.getResErr = boom
	if err := svc.ReserveOrderStock(ctx, oid, "ORB-1", "R", "S", "C", "US", "1", lines); !errors.Is(err, boom) {
		t.Fatal("expected getResErr")
	}
	st.getResErr = nil
	st.reservation = &invdomain.StockReservation{OrderID: oid, Status: invdomain.ReservationStatusReserved}
	if err := svc.ReserveOrderStock(ctx, oid, "ORB-1", "R", "S", "C", "US", "1", lines); err != nil {
		t.Fatal("expected idempotent existing reservation no-op")
	}
	st.reservation = nil
	st.lockErr = boom
	if err := svc.ReserveOrderStock(ctx, oid, "ORB-1", "R", "S", "C", "US", "1", lines); !errors.Is(err, boom) {
		t.Fatal("expected lockErr")
	}
	st.lockErr = nil
	st.locked = map[uuid.UUID]*invdomain.StockItem{} // missing SKU triggers unprovisioned shortage branch
	if err := svc.ReserveOrderStock(ctx, oid, "ORB-1", "R", "S", "C", "US", "1", lines[:2]); err != nil {
		t.Fatalf("unexpected error on unprovisioned shortage: %v", err)
	}
	// Reserve invariant error branch (qty <= 0 when stock item exists)
	st.locked = map[uuid.UUID]*invdomain.StockItem{pid: item}
	if err := svc.ReserveOrderStock(ctx, oid, "ORB-1", "R", "S", "C", "US", "1", []invapp.ReserveOrderStockLine{{ProductID: pid, SKU: "S1", Quantity: 0}}); err == nil {
		t.Fatal("expected reserve invariant error for qty=0")
	}

	// ReleaseOrderStock: getResErr, nil/non-reserved no-op, lockErr
	st.getResErr = boom
	if err := svc.ReleaseOrderStock(ctx, oid, "ORB-1"); !errors.Is(err, boom) {
		t.Fatal("expected getResErr")
	}
	st.getResErr = nil
	st.reservation = nil
	if err := svc.ReleaseOrderStock(ctx, oid, "ORB-1"); err != nil {
		t.Fatal("expected nil reservation no-op")
	}
	st.reservation = &invdomain.StockReservation{OrderID: oid, Status: invdomain.ReservationStatusReserved, Lines: []invdomain.StockReservationLine{{ProductID: pid, Quantity: 1}}}
	st.lockErr = boom
	if err := svc.ReleaseOrderStock(ctx, oid, "ORB-1"); !errors.Is(err, boom) {
		t.Fatal("expected lockErr")
	}
	st.lockErr = nil

	// CommitDispatchedStock: getResErr, nil no-op, lockErr
	st.getResErr = boom
	if err := svc.CommitDispatchedStock(ctx, oid, "SHP-1"); !errors.Is(err, boom) {
		t.Fatal("expected getResErr")
	}
	st.getResErr = nil
	st.reservation = nil
	if err := svc.CommitDispatchedStock(ctx, oid, "SHP-1"); err != nil {
		t.Fatal("expected nil reservation no-op")
	}
	st.reservation = &invdomain.StockReservation{OrderID: oid, Status: invdomain.ReservationStatusReserved, Lines: []invdomain.StockReservationLine{{ProductID: pid, Quantity: 1}}}
	st.lockErr = boom
	if err := svc.CommitDispatchedStock(ctx, oid, "SHP-1"); !errors.Is(err, boom) {
		t.Fatal("expected lockErr")
	}
	st.lockErr = nil

	// MarkStockDiscontinued: lockErr + nil item no-op
	st.lockErr = boom
	if err := svc.MarkStockDiscontinued(ctx, pid); !errors.Is(err, boom) {
		t.Fatal("expected lockErr")
	}
	st.lockErr = nil
	st.locked = map[uuid.UUID]*invdomain.StockItem{}
	if err := svc.MarkStockDiscontinued(ctx, pid); err != nil {
		t.Fatal("expected nil item no-op")
	}

	// Queries: errors + nil slices + limit clamping
	st.qItemsErr = boom
	if _, err := svc.GetStockItems(ctx, false); !errors.Is(err, boom) {
		t.Fatal("expected qItemsErr")
	}
	st.qItemsErr = nil
	if r, err := svc.GetStockItems(ctx, false); err != nil || r.Value() == nil {
		t.Fatal("expected non-nil empty stock slice")
	}

	st.qByProdErr = boom
	if _, err := svc.GetStockByProduct(ctx, pid); !errors.Is(err, boom) {
		t.Fatal("expected qByProdErr")
	}

	st.qMovErr = boom
	if _, err := svc.GetStockMovements(ctx, nil, 0); !errors.Is(err, boom) {
		t.Fatal("expected qMovErr")
	}
	st.qMovErr = nil
	if r, err := svc.GetStockMovements(ctx, nil, 999); err != nil || r.Value() == nil {
		t.Fatal("expected non-nil empty movements slice with clamped limit")
	}
}
