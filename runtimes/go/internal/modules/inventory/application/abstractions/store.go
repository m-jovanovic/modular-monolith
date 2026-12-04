package abstractions

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/movements/getstockmovements"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/application/stock/getstockbyproduct"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
)

type (
	StockItemResponse     = getstockbyproduct.StockItemResponse
	StockMovementResponse = getstockmovements.StockMovementResponse
)

// Store abstracts transactional write persistence + read projections in the inventory schema.
type Store interface {
	PurchaseOrderStore
	GetByProductID(ctx context.Context, productID uuid.UUID) (*invdomain.StockItem, error)
	InsertProvisionedStock(ctx context.Context, item *invdomain.StockItem, mv *invdomain.StockMovement) error
	SaveStockMutation(ctx context.Context, item *invdomain.StockItem, mv *invdomain.StockMovement) error

	ExecuteInTx(ctx context.Context, fn func(txCtx context.Context) error) error
	GetReservationByOrderID(ctx context.Context, orderID uuid.UUID) (*invdomain.StockReservation, error)
	GetByProductIDsForUpdate(ctx context.Context, productIDs []uuid.UUID) (map[uuid.UUID]*invdomain.StockItem, error)
	SaveReservationBatch(ctx context.Context, mutatedItems []*invdomain.StockItem, movements []invdomain.StockMovement, reservation *invdomain.StockReservation, isNewReservation bool) error

	QueryStockItems(ctx context.Context, lowStockOnly bool) ([]StockItemResponse, error)
	QueryStockByProductID(ctx context.Context, productID uuid.UUID) (*StockItemResponse, error)
	QueryStockMovements(ctx context.Context, productID *uuid.UUID, limit int) ([]StockMovementResponse, error)
}
