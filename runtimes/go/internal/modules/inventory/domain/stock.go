package domain

import (
	"fmt"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

type StockMovementType string

const (
	MovementInitialStock StockMovementType = "InitialStock"
	MovementRestock      StockMovementType = "Restock"
	MovementAdjustment   StockMovementType = "Adjustment"
	MovementReserved     StockMovementType = "Reserved"
	MovementReleased     StockMovementType = "Released"
	MovementDispatched   StockMovementType = "Dispatched"
)

type ReservationStatus string

const (
	ReservationStatusReserved  ReservationStatus = "Reserved"
	ReservationStatusCommitted ReservationStatus = "Committed"
	ReservationStatusReleased  ReservationStatus = "Released"
	ReservationStatusRejected  ReservationStatus = "Rejected"
)

const (
	EventTypeOrderStockReserved = "OrderStockReservedDomainEvent"
	EventTypeOrderStockRejected = "OrderStockRejectedDomainEvent"
	EventTypeLowStockDetected   = "LowStockDetectedDomainEvent"
)

type ReservedLineSnapshot struct {
	ProductID   uuid.UUID `json:"productId"`
	SKU         string    `json:"sku"`
	ProductName string    `json:"productName"`
	Quantity    int       `json:"quantity"`
}

type OrderStockReservedDomainEvent struct {
	domain.BaseDomainEvent
	OrderID            uuid.UUID              `json:"orderId"`
	OrderNumber        string                 `json:"orderNumber"`
	RecipientName      string                 `json:"recipientName"`
	ShippingStreet     string                 `json:"shippingStreet"`
	ShippingCity       string                 `json:"shippingCity"`
	ShippingCountry    string                 `json:"shippingCountry"`
	ShippingPostalCode string                 `json:"shippingPostalCode"`
	ReservedItems      []ReservedLineSnapshot `json:"reservedItems"`
}

type OrderStockRejectedDomainEvent struct {
	domain.BaseDomainEvent
	OrderID     uuid.UUID `json:"orderId"`
	OrderNumber string    `json:"orderNumber"`
	Reason      string    `json:"reason"`
}

type LowStockDetectedDomainEvent struct {
	domain.BaseDomainEvent
	ProductID         uuid.UUID `json:"productId"`
	SKU               string    `json:"sku"`
	ProductName       string    `json:"productName"`
	AvailableQuantity int       `json:"availableQuantity"`
	ReorderThreshold  int       `json:"reorderThreshold"`
}

func ErrStockItemNotFound(productID uuid.UUID) domain.Error {
	return domain.NewNotFound("Inventory.StockItemNotFound", fmt.Sprintf("Stock item for product '%s' was not found.", productID))
}

func ErrInsufficientStock(sku string, requested, available int) domain.Error {
	return domain.NewConflict(
		"Inventory.InsufficientStock",
		fmt.Sprintf("Insufficient available stock for SKU '%s': requested %d, available %d.", sku, requested, available),
	)
}

var (
	ErrInvalidQuantity      = domain.NewProblem("Inventory.InvalidQuantity", "Stock quantity must be positive.")
	ErrDiscontinuedProduct  = domain.NewProblem("Inventory.DiscontinuedProduct", "Cannot restock a discontinued product.")
	ErrNegativeOnHandResult = domain.NewProblem("Inventory.NegativeOnHand", "Stock adjustment cannot reduce available stock below zero.")
)

type StockMovement struct {
	ID            uuid.UUID
	StockItemID   uuid.UUID
	ProductID     uuid.UUID
	SKU           string
	MovementType  StockMovementType
	QuantityDelta int
	Reference     string
	OccurredAtUTC time.Time
}

func newMovement(stockItemID, productID uuid.UUID, sku string, mType StockMovementType, delta int, ref string, now time.Time) StockMovement {
	return StockMovement{
		ID:            uuid.New(),
		StockItemID:   stockItemID,
		ProductID:     productID,
		SKU:           sku,
		MovementType:  mType,
		QuantityDelta: delta,
		Reference:     ref,
		OccurredAtUTC: now.UTC(),
	}
}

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
	if initialQty < 0 {
		initialQty = 0
	}
	if reorderThreshold < 0 {
		reorderThreshold = 0
	}
	ts := now.UTC()
	item := &StockItem{
		ID:               uuid.New(),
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
		m := newMovement(item.ID, item.ProductID, item.SKU, MovementInitialStock, initialQty, "Catalog publish provisioning", ts)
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
	ts := now.UTC()
	s.QuantityOnHand += quantity
	s.UpdatedAtUTC = ts

	ref := strings.TrimSpace(reference)
	if ref == "" {
		ref = "Manual warehouse restock"
	}
	return domain.Success(newMovement(s.ID, s.ProductID, s.SKU, MovementRestock, quantity, ref, ts))
}

func (s *StockItem) Adjust(quantityDelta int, newReorderThreshold *int, reason string, now time.Time) domain.Result[StockMovement] {
	projected := s.QuantityOnHand + quantityDelta
	if projected < s.QuantityReserved {
		return domain.Failure[StockMovement](ErrNegativeOnHandResult)
	}
	ts := now.UTC()
	s.QuantityOnHand = projected
	if newReorderThreshold != nil {
		rt := *newReorderThreshold
		if rt < 0 {
			rt = 0
		}
		s.ReorderThreshold = rt
	}
	s.UpdatedAtUTC = ts
	s.checkLowStock(ts)

	ref := strings.TrimSpace(reason)
	if ref == "" {
		ref = "Inventory cycle count adjustment"
	}
	return domain.Success(newMovement(s.ID, s.ProductID, s.SKU, MovementAdjustment, quantityDelta, ref, ts))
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

	return domain.Success(newMovement(
		s.ID,
		s.ProductID,
		s.SKU,
		MovementReserved,
		-quantity,
		fmt.Sprintf("Reserved for order %s", orderNumber),
		ts,
	))
}

func (s *StockItem) ReleaseReservation(quantity int, orderNumber string, now time.Time) StockMovement {
	if quantity < 0 {
		quantity = 0
	}
	released := quantity
	if released > s.QuantityReserved {
		released = s.QuantityReserved
	}
	ts := now.UTC()
	s.QuantityReserved -= released
	s.UpdatedAtUTC = ts

	return newMovement(
		s.ID,
		s.ProductID,
		s.SKU,
		MovementReleased,
		released,
		fmt.Sprintf("Released from cancelled order %s", orderNumber),
		ts,
	)
}

func (s *StockItem) CommitDispatch(quantity int, shipmentNumber string, now time.Time) StockMovement {
	if quantity < 0 {
		quantity = 0
	}
	committed := quantity
	if committed > s.QuantityReserved {
		committed = s.QuantityReserved
	}
	ts := now.UTC()
	s.QuantityReserved -= committed
	if s.QuantityOnHand >= committed {
		s.QuantityOnHand -= committed
	} else {
		s.QuantityOnHand = 0
	}
	s.UpdatedAtUTC = ts

	return newMovement(
		s.ID,
		s.ProductID,
		s.SKU,
		MovementDispatched,
		-committed,
		fmt.Sprintf("Dispatched in shipment %s", shipmentNumber),
		ts,
	)
}

func (s *StockItem) MarkDiscontinued(now time.Time) {
	s.IsDiscontinued = true
	s.UpdatedAtUTC = now.UTC()
}

func (s *StockItem) checkLowStock(now time.Time) {
	if s.AvailableQuantity() <= s.ReorderThreshold && !s.IsDiscontinued {
		s.Raise(LowStockDetectedDomainEvent{
			BaseDomainEvent: domain.BaseDomainEvent{
				ID:            uuid.New(),
				OccurredAtUTC: now.UTC(),
				Type:          EventTypeLowStockDetected,
			},
			ProductID:         s.ProductID,
			SKU:               s.SKU,
			ProductName:       s.ProductName,
			AvailableQuantity: s.AvailableQuantity(),
			ReorderThreshold:  s.ReorderThreshold,
		})
	}
}

type StockReservationLine struct {
	ID                 uuid.UUID
	StockReservationID uuid.UUID
	ProductID          uuid.UUID
	SKU                string
	ProductName        string
	Quantity           int
}

type StockReservation struct {
	domain.Aggregate
	ID                 uuid.UUID
	OrderID            uuid.UUID
	OrderNumber        string
	RecipientName      string
	ShippingStreet     string
	ShippingCity       string
	ShippingCountry    string
	ShippingPostalCode string
	Status             ReservationStatus
	RejectionReason    *string
	CreatedAtUTC       time.Time
	UpdatedAtUTC       time.Time
	Lines              []StockReservationLine
}

func CreateReservedReservation(
	orderID uuid.UUID,
	orderNumber, recipientName, street, city, country, postal string,
	snapshots []ReservedLineSnapshot,
	now time.Time,
) *StockReservation {
	id := uuid.New()
	ts := now.UTC()
	lines := make([]StockReservationLine, 0, len(snapshots))
	for _, sn := range snapshots {
		lines = append(lines, StockReservationLine{
			ID:                 uuid.New(),
			StockReservationID: id,
			ProductID:          sn.ProductID,
			SKU:                sn.SKU,
			ProductName:        sn.ProductName,
			Quantity:           sn.Quantity,
		})
	}
	res := &StockReservation{
		ID:                 id,
		OrderID:            orderID,
		OrderNumber:        orderNumber,
		RecipientName:      recipientName,
		ShippingStreet:     street,
		ShippingCity:       city,
		ShippingCountry:    country,
		ShippingPostalCode: postal,
		Status:             ReservationStatusReserved,
		CreatedAtUTC:       ts,
		UpdatedAtUTC:       ts,
		Lines:              lines,
	}
	res.Raise(OrderStockReservedDomainEvent{
		BaseDomainEvent: domain.BaseDomainEvent{
			ID:            uuid.New(),
			OccurredAtUTC: ts,
			Type:          EventTypeOrderStockReserved,
		},
		OrderID:            orderID,
		OrderNumber:        orderNumber,
		RecipientName:      recipientName,
		ShippingStreet:     street,
		ShippingCity:       city,
		ShippingCountry:    country,
		ShippingPostalCode: postal,
		ReservedItems:      snapshots,
	})
	return res
}

func CreateRejectedReservation(
	orderID uuid.UUID,
	orderNumber, recipientName, street, city, country, postal, reason string,
	now time.Time,
) *StockReservation {
	ts := now.UTC()
	rcopy := reason
	res := &StockReservation{
		ID:                 uuid.New(),
		OrderID:            orderID,
		OrderNumber:        orderNumber,
		RecipientName:      recipientName,
		ShippingStreet:     street,
		ShippingCity:       city,
		ShippingCountry:    country,
		ShippingPostalCode: postal,
		Status:             ReservationStatusRejected,
		RejectionReason:    &rcopy,
		CreatedAtUTC:       ts,
		UpdatedAtUTC:       ts,
	}
	res.Raise(OrderStockRejectedDomainEvent{
		BaseDomainEvent: domain.BaseDomainEvent{
			ID:            uuid.New(),
			OccurredAtUTC: ts,
			Type:          EventTypeOrderStockRejected,
		},
		OrderID:     orderID,
		OrderNumber: orderNumber,
		Reason:      reason,
	})
	return res
}

func (r *StockReservation) MarkReleased(now time.Time) bool {
	if r.Status != ReservationStatusReserved {
		return false
	}
	r.Status = ReservationStatusReleased
	r.UpdatedAtUTC = now.UTC()
	return true
}

func (r *StockReservation) MarkCommitted(now time.Time) bool {
	if r.Status != ReservationStatusReserved {
		return false
	}
	r.Status = ReservationStatusCommitted
	r.UpdatedAtUTC = now.UTC()
	return true
}
