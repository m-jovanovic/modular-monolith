package unit_test

import (
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	catdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/domain"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
	orddomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/domain"
	shpdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/domain"
	usersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
)

func TestUsersAggregateInvariants(t *testing.T) {
	now := time.Date(2026, 12, 3, 12, 0, 0, 0, time.UTC)
	res := usersdomain.CreateUser("  Admin@Orbit.IO ", " Elena ", " Vance ", "HASH-SALT", usersdomain.RoleAdmin, now)
	if res.IsFailure() {
		t.Fatalf("unexpected failure creating user: %v", res.Error())
	}
	u := res.Value()
	if u.Email != "admin@orbit.io" || u.FirstName != "Elena" || len(u.DomainEvents()) != 1 {
		t.Fatalf("unexpected user state: %+v", u)
	}
	u.ClearDomainEvents()

	// Unchanged profile should not raise domain event.
	if r := u.UpdateProfile("Elena", "Vance", now); r.IsFailure() || len(u.DomainEvents()) != 0 {
		t.Fatal("unchanged profile should not emit UserProfileUpdatedDomainEvent")
	}

	// Changed profile raises UserProfileUpdatedDomainEvent.
	if r := u.UpdateProfile("Elena", "Kowalski", now); r.IsFailure() || len(u.DomainEvents()) != 1 {
		t.Fatal("expected UserProfileUpdatedDomainEvent when profile changes")
	}
}

func TestCatalogProductLifecycleInvariants(t *testing.T) {
	now := time.Date(2026, 12, 3, 12, 0, 0, 0, time.UTC)
	catID := uuid.New()

	if bad := catdomain.CreateDraftProduct(catID, "SKU-1", "Test", "", 0, "USD", 100, 5, 2, now); bad.IsSuccess() {
		t.Fatal("expected non-positive unit price to fail")
	}

	draftRes := catdomain.CreateDraftProduct(catID, " sku-blade ", "Blade", "Desc", 4250.556, "usd", 5000, 10, 3, now)
	if draftRes.IsFailure() {
		t.Fatalf("CreateDraftProduct failed: %v", draftRes.Error())
	}
	p := draftRes.Value()
	if p.Status != catdomain.ProductStatusDraft || p.UnitPrice != 4250.56 || p.SKU != "SKU-BLADE" {
		t.Fatalf("unexpected draft product fields: %+v", p)
	}

	if pub := p.Publish(now); pub.IsFailure() || p.Status != catdomain.ProductStatusActive {
		t.Fatalf("Publish failed: %v", pub.Error())
	}
	if dupPub := p.Publish(now); dupPub.IsSuccess() {
		t.Fatal("expected publishing already-active product to return conflict")
	}
	p.ClearDomainEvents()

	if pr := p.UpdatePrice(4500.00, now); pr.IsFailure() || len(p.DomainEvents()) != 1 {
		t.Fatal("expected active product price change to emit ProductPriceUpdatedDomainEvent")
	}
	p.ClearDomainEvents()

	if disc := p.Discontinue(now); disc.IsFailure() || p.Status != catdomain.ProductStatusDiscontinued || len(p.DomainEvents()) != 1 {
		t.Fatal("expected discontinuing active product to emit ProductDiscontinuedDomainEvent")
	}
	if modErr := p.UpdatePrice(4000, now); modErr.IsSuccess() {
		t.Fatal("expected modifying discontinued product to fail")
	}
}

func TestInventoryStockReservationLowStockReleaseAndCommit(t *testing.T) {
	now := time.Date(2026, 12, 3, 12, 0, 0, 0, time.UTC)
	item, initMv := invdomain.ProvisionStockItem(uuid.New(), "gpu-h200", "GPU Accelerator", 5, 2, now)
	if initMv == nil || item.AvailableQuantity() != 5 {
		t.Fatalf("unexpected provisioned item: %+v", item)
	}

	if over := item.Reserve(6, "ORB-20261203-AAAAAAAA", now); over.IsSuccess() {
		t.Fatal("expected reserving more than available quantity to fail")
	}

	resMv := item.Reserve(3, "ORB-20261203-AAAAAAAA", now)
	if resMv.IsFailure() {
		t.Fatalf("Reserve failed: %v", resMv.Error())
	}
	if item.AvailableQuantity() != 2 || item.QuantityReserved != 3 {
		t.Fatalf("unexpected quantities after reserve: onHand=%d reserved=%d", item.QuantityOnHand, item.QuantityReserved)
	}
	if len(item.DomainEvents()) != 1 {
		t.Fatal("expected LowStockDetectedDomainEvent when available (2) <= threshold (2)")
	}

	relMv := item.ReleaseReservation(1, "ORB-20261203-AAAAAAAA", now)
	if relMv.QuantityDelta != 1 || item.QuantityReserved != 2 || item.AvailableQuantity() != 3 {
		t.Fatalf("unexpected state after release: %+v", item)
	}

	comMv := item.CommitDispatch(2, "SHP-20261203-BBBBBBBB", now)
	if comMv.QuantityDelta != -2 || item.QuantityReserved != 0 || item.QuantityOnHand != 3 {
		t.Fatalf("unexpected state after dispatch commit: %+v", item)
	}
}

func TestOrdersAndShipmentsStateTransitions(t *testing.T) {
	now := time.Date(2026, 12, 3, 12, 0, 0, 0, time.UTC)
	pid := uuid.New()
	ordRes := orddomain.CreateOrder(
		uuid.New(),
		"Liam O'Connor",
		"Data Center Receiving",
		"buyer@orbit.io",
		"742 Evergreen Terrace",
		"Austin",
		"USA",
		"78701",
		"USD",
		[]orddomain.OrderLineSnapshot{
			{ProductID: pid, SKU: "OPT-QSFP-DD", ProductName: "Transceiver", Quantity: 3, UnitPrice: 390.00},
		},
		now,
	)
	if ordRes.IsFailure() {
		t.Fatalf("CreateOrder failed: %v", ordRes.Error())
	}
	ord := ordRes.Value()
	if !strings.HasPrefix(ord.OrderNumber, "ORB-20261203-") || ord.TotalAmount != 1170.00 {
		t.Fatalf("unexpected order number or total: %+v", ord)
	}

	ord.ConfirmStock(now)
	if ord.Status != orddomain.OrderStatusConfirmed {
		t.Fatalf("expected Confirmed status, got %s", ord.Status)
	}

	sh := shpdomain.CreateShipment(
		ord.ID,
		ord.OrderNumber,
		"Data Center Receiving",
		"742 Evergreen Terrace",
		"Austin",
		"USA",
		"78701",
		[]shpdomain.ShipmentItemInput{{ProductID: pid, SKU: "OPT-QSFP-DD", ProductName: "Transceiver", Quantity: 3}},
		now,
	)
	if !strings.HasPrefix(sh.ShipmentNumber, "SHP-20261203-") || sh.Status != shpdomain.ShipmentStatusPending {
		t.Fatalf("unexpected shipment initial state: %+v", sh)
	}
	if r := sh.StartPicking(now); r.IsFailure() || sh.Status != shpdomain.ShipmentStatusPicking {
		t.Fatal("StartPicking failed")
	}
	if r := sh.MarkPacked(now); r.IsFailure() || sh.Status != shpdomain.ShipmentStatusPacked {
		t.Fatal("MarkPacked failed")
	}
	if r := sh.Dispatch("DHL Express", nil, now); r.IsFailure() || sh.Status != shpdomain.ShipmentStatusDispatched {
		t.Fatal("Dispatch failed")
	}
	if sh.TrackingCode == nil || !strings.HasPrefix(*sh.TrackingCode, "TRK-") || len(*sh.TrackingCode) != 14 {
		t.Fatalf("expected auto-generated TRK-<10HEX> tracking code, got %v", sh.TrackingCode)
	}
	if cancelAfterDispatch := sh.CancelBeforeDispatch(now); cancelAfterDispatch.IsSuccess() {
		t.Fatal("expected cancelling already-dispatched shipment to fail")
	}
	if r := sh.ConfirmDelivery(now); r.IsFailure() || sh.Status != shpdomain.ShipmentStatusDelivered {
		t.Fatal("ConfirmDelivery failed")
	}

	ord.MarkShipped(*sh.Carrier, *sh.TrackingCode, now)
	if cancelShipped := ord.Cancel("too late", now); cancelShipped.IsSuccess() {
		t.Fatal("expected cancelling shipped order to return 409 conflict")
	}
	ord.MarkDelivered(now)
	if ord.Status != orddomain.OrderStatusDelivered {
		t.Fatalf("expected Delivered order status, got %s", ord.Status)
	}
}
