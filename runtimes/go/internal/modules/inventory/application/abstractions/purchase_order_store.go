package abstractions

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/purchaseorders/getpurchaseorders"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
)

type PurchaseOrderStore interface {
	getpurchaseorders.Reader
	InsertPurchaseOrder(context.Context, *invdomain.PurchaseOrder) error
	GetPurchaseOrderForUpdate(context.Context, uuid.UUID) (*invdomain.PurchaseOrder, error)
	GetReceiptQuantity(context.Context, uuid.UUID, string) (int, error)
	InsertReceipt(context.Context, uuid.UUID, invdomain.PurchaseReceipt) error
	UpdatePurchaseOrder(context.Context, *invdomain.PurchaseOrder) error
}
