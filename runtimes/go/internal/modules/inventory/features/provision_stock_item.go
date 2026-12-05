package features

import (
	"context"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	catcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/contracts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/database"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
)

type ProvisionStockItemCommand struct {
	ProductID        uuid.UUID
	SKU              string
	ProductName      string
	InitialQuantity  int
	ReorderThreshold int
}

type ProvisionStockItemHandler struct {
	db    *database.DB
	clock application.Clock
}

func NewProvisionStockItemHandler(db *database.DB, clock application.Clock) *ProvisionStockItemHandler {
	return &ProvisionStockItemHandler{db: db, clock: clock}
}

func (h *ProvisionStockItemHandler) Handle(ctx context.Context, cmd ProvisionStockItemCommand) error {
	existing, err := h.db.GetStockItem(ctx, cmd.ProductID)
	if err != nil {
		return err
	}
	if existing != nil {
		return nil
	}
	item, mv := invdomain.ProvisionStockItem(cmd.ProductID, cmd.SKU, cmd.ProductName, cmd.InitialQuantity, cmd.ReorderThreshold, h.clock.NowUTC())
	return h.db.InsertProvisionedStock(ctx, item, mv)
}

type ProductPublishedIntegrationEventHandler struct {
	handler *ProvisionStockItemHandler
}

func NewProductPublishedIntegrationEventHandler(handler *ProvisionStockItemHandler) *ProductPublishedIntegrationEventHandler {
	return &ProductPublishedIntegrationEventHandler{handler: handler}
}

func (h *ProductPublishedIntegrationEventHandler) Handle(ctx context.Context, _ pgx.Tx, evt catcontracts.ProductPublishedIntegrationEvent) error {
	return h.handler.Handle(ctx, ProvisionStockItemCommand{
		ProductID:        evt.ProductID,
		SKU:              evt.SKU,
		ProductName:      evt.Name,
		InitialQuantity:  evt.InitialStockQuantity,
		ReorderThreshold: evt.ReorderThreshold,
	})
}
