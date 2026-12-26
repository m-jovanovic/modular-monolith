package domain

import (
	"fmt"
	"math"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

type StockItem struct {
	domain.Aggregate
	ID               uuid.UUID
	ProductID        uuid.UUID
	SKU              string
	ProductName      string
	QuantityOnHand   int
	QuantityReserved int
	ReorderThreshold int
	IsDiscontinued   bool
	UpdatedAtUTC     time.Time
	Xmin             string
}

func (s *StockItem) AvailableQuantity() int {
	return s.QuantityOnHand - s.QuantityReserved
}

func ProvisionStockItem(productID uuid.UUID, sku, productName string, initialQty, reorderThreshold int, now time.Time) (*StockItem, *StockMovement) {
	initialQty = max(0, initialQty)
	reorderThreshold = max(0, reorderThreshold)
	ts := now.UTC()
	item := &StockItem{
		ID:               uuid.Must(uuid.NewV7()),
		ProductID:        productID,
		SKU:              strings.ToUpper(strings.TrimSpace(sku)),
		ProductName:      strings.TrimSpace(productName),
		QuantityOnHand:   initialQty,
		QuantityReserved: 0,
		ReorderThreshold: reorderThreshold,
		IsDiscontinued:   false,
		UpdatedAtUTC:     ts,
	}
	var mv *StockMovement
	if initialQty > 0 {
		m := item.movement(MovementInitialStock, initialQty, "Opening stock", ts)
		mv = &m
	}
	return item, mv
}

func (s *StockItem) Restock(quantity int, reference string, now time.Time) domain.Result[StockMovement] {
	if s.IsDiscontinued {
		return domain.Failure[StockMovement](ErrDiscontinuedProduct)
	}
	if quantity <= 0 {
		return domain.Failure[StockMovement](ErrInvalidQuantity)
	}
	if quantity > math.MaxInt32-s.QuantityOnHand {
		return domain.Failure[StockMovement](ErrStockCapacityExceeded)
	}
	ts := now.UTC()
	s.QuantityOnHand += quantity
	s.UpdatedAtUTC = ts

	ref := strings.TrimSpace(reference)
	if ref == "" {
		ref = "Manual warehouse restock"
	}
	return domain.Success(s.movement(MovementRestock, quantity, ref, ts))
}

func (s *StockItem) Adjust(quantityDelta int, newReorderThreshold *int, reason string, now time.Time) domain.Result[StockMovement] {
	if quantityDelta > math.MaxInt32-s.QuantityOnHand {
		return domain.Failure[StockMovement](ErrStockCapacityExceeded)
	}
	projected := s.QuantityOnHand + quantityDelta
	if projected < s.QuantityReserved {
		return domain.Failure[StockMovement](ErrNegativeOnHandResult)
	}
	ts := now.UTC()
	s.QuantityOnHand = projected
	if newReorderThreshold != nil {
		s.ReorderThreshold = max(0, *newReorderThreshold)
	}
	s.UpdatedAtUTC = ts
	s.checkLowStock(ts)

	return domain.Success(s.movement(MovementAdjustment, quantityDelta, strings.TrimSpace(reason), ts))
}

func (s *StockItem) Reserve(quantity int, orderNumber string, now time.Time) domain.Result[StockMovement] {
	if quantity <= 0 {
		return domain.Failure[StockMovement](ErrInvalidQuantity)
	}
	if s.AvailableQuantity() < quantity {
		return domain.Failure[StockMovement](ErrInsufficientStock(s.SKU, quantity, s.AvailableQuantity()))
	}
	ts := now.UTC()
	s.QuantityReserved += quantity
	s.UpdatedAtUTC = ts
	s.checkLowStock(ts)

	return domain.Success(s.movement(MovementReserved, -quantity, fmt.Sprintf("Reserved for order %s", orderNumber), ts))
}

func (s *StockItem) ReleaseReservation(quantity int, orderNumber string, now time.Time) StockMovement {
	released := max(0, min(quantity, s.QuantityReserved))
	ts := now.UTC()
	s.QuantityReserved -= released
	s.UpdatedAtUTC = ts

	return s.movement(MovementReleased, released, fmt.Sprintf("Released from cancelled order %s", orderNumber), ts)
}

// DispatchReleased takes shipped units off the shelf when their reservation was already released,
// without touching what other orders hold reserved.
func (s *StockItem) DispatchReleased(quantity int, shipmentNumber string, now time.Time) StockMovement {
	dispatched := max(0, min(quantity, s.QuantityOnHand))
	ts := now.UTC()
	s.QuantityOnHand -= dispatched
	s.UpdatedAtUTC = ts
	return s.movement(MovementDispatched, -dispatched, "Dispatched in shipment "+shipmentNumber+" after its order was cancelled", ts)
}

func (s *StockItem) CommitDispatch(quantity int, shipmentNumber string, now time.Time) StockMovement {
	committed := max(0, min(quantity, s.QuantityReserved))
	ts := now.UTC()
	s.QuantityReserved -= committed
	s.QuantityOnHand = max(0, s.QuantityOnHand-committed)
	s.UpdatedAtUTC = ts

	return s.movement(MovementDispatched, -committed, fmt.Sprintf("Dispatched in shipment %s", shipmentNumber), ts)
}

func (s *StockItem) MarkDiscontinued(now time.Time) {
	s.IsDiscontinued = true
	s.UpdatedAtUTC = now.UTC()
}

func (s *StockItem) checkLowStock(now time.Time) {
	if s.AvailableQuantity() <= s.ReorderThreshold && !s.IsDiscontinued {
		s.Raise(LowStockDetectedDomainEvent{
			BaseDomainEvent:   domain.NewBaseDomainEvent(EventTypeLowStockDetected, now),
			ProductID:         s.ProductID,
			SKU:               s.SKU,
			ProductName:       s.ProductName,
			AvailableQuantity: s.AvailableQuantity(),
			ReorderThreshold:  s.ReorderThreshold,
		})
	}
}
