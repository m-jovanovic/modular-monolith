package domain

import (
	"strings"
	"time"
	"unicode/utf8"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

type PurchaseOrderStatus string

const (
	PurchaseOrderOpen      PurchaseOrderStatus = "Open"
	PurchaseOrderPartial   PurchaseOrderStatus = "PartiallyReceived"
	PurchaseOrderReceived  PurchaseOrderStatus = "Received"
	PurchaseOrderCancelled PurchaseOrderStatus = "Cancelled"
)

type PurchaseOrder struct {
	ID               uuid.UUID
	ProductID        uuid.UUID
	Supplier         string
	OrderedQuantity  int
	ReceivedQuantity int
	Status           PurchaseOrderStatus
	CreatedAtUTC     time.Time
	UpdatedAtUTC     time.Time
}

var (
	ErrPurchaseOrderNotFound     = domain.NewNotFound("Inventory.PurchaseOrderNotFound", "Purchase order was not found.")
	ErrPurchaseOrderDiscontinued = domain.NewConflict("Inventory.DiscontinuedProduct", "Cannot order or receive a discontinued product.")
	ErrPurchaseOrderClosed       = domain.NewConflict("Inventory.PurchaseOrderClosed", "This purchase order is closed.")
	ErrReceiptReferenceConflict  = domain.NewConflict("Inventory.ReceiptReferenceConflict", "This receipt reference was already used with a different quantity.")
)

func validatePurchaseQuantity(quantity int) domain.Error {
	if quantity < 1 || quantity > 1000000 {
		return domain.NewValidation(domain.NewValidationFieldError("Quantity.Invalid", "Quantity must be between 1 and 1,000,000."))
	}
	return domain.Error{}
}

func NewPurchaseOrder(productID uuid.UUID, supplier string, quantity int, now time.Time) domain.Result[*PurchaseOrder] {
	supplier = strings.TrimSpace(supplier)
	if productID == uuid.Nil {
		return domain.Failure[*PurchaseOrder](domain.NewValidation(domain.NewValidationFieldError("ProductId.Invalid", "A product is required.")))
	}
	if supplier == "" || utf8.RuneCountInString(supplier) > 120 {
		return domain.Failure[*PurchaseOrder](domain.NewValidation(domain.NewValidationFieldError("Supplier.Invalid", "Supplier must have between 1 and 120 characters.")))
	}
	if err := validatePurchaseQuantity(quantity); !err.IsZero() {
		return domain.Failure[*PurchaseOrder](err)
	}
	return domain.Success(&PurchaseOrder{ID: uuid.New(), ProductID: productID, Supplier: supplier, OrderedQuantity: quantity, Status: PurchaseOrderOpen, CreatedAtUTC: now, UpdatedAtUTC: now})
}

type PurchaseReceipt struct {
	Quantity  int
	Reference string
}

func NewPurchaseReceipt(quantity int, reference string) domain.Result[PurchaseReceipt] {
	reference = strings.TrimSpace(reference)
	if err := validatePurchaseQuantity(quantity); !err.IsZero() {
		return domain.Failure[PurchaseReceipt](err)
	}
	if reference == "" || utf8.RuneCountInString(reference) > 100 {
		return domain.Failure[PurchaseReceipt](domain.NewValidation(domain.NewValidationFieldError("ReceiptReference.Invalid", "Receipt reference must have between 1 and 100 characters.")))
	}
	return domain.Success(PurchaseReceipt{Quantity: quantity, Reference: reference})
}

func (p *PurchaseOrder) Receive(receipt PurchaseReceipt, now time.Time) domain.Result[struct{}] {
	if p.Status != PurchaseOrderOpen && p.Status != PurchaseOrderPartial {
		return domain.FailureUnit(ErrPurchaseOrderClosed)
	}
	if receipt.Quantity > p.OrderedQuantity-p.ReceivedQuantity {
		return domain.FailureUnit(domain.NewConflict("Inventory.OverReceipt", "Quantity exceeds the remaining purchase order balance."))
	}
	p.ReceivedQuantity += receipt.Quantity
	p.Status = PurchaseOrderPartial
	if p.ReceivedQuantity == p.OrderedQuantity {
		p.Status = PurchaseOrderReceived
	}
	p.UpdatedAtUTC = now
	return domain.SuccessUnit()
}

func (p *PurchaseOrder) Cancel(now time.Time) domain.Result[struct{}] {
	if p.Status == PurchaseOrderReceived {
		return domain.FailureUnit(ErrPurchaseOrderClosed)
	}
	if p.Status != PurchaseOrderCancelled {
		p.Status = PurchaseOrderCancelled
		p.UpdatedAtUTC = now
	}
	return domain.SuccessUnit()
}
