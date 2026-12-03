package application

import (
	"bytes"
	"context"
	"fmt"
	"sort"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	catie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/integrationevents"
	invdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/domain"
	invie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/inventory/integrationevents"
	ordie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/integrationevents"
	shpie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/shipments/integrationevents"
)

type StockItemResponse struct {
	ID                string `json:"id"`
	ProductID         string `json:"productId"`
	SKU               string `json:"sku"`
	ProductName       string `json:"productName"`
	QuantityOnHand    int    `json:"quantityOnHand"`
	QuantityReserved  int    `json:"quantityReserved"`
	AvailableQuantity int    `json:"availableQuantity"`
	ReorderThreshold  int    `json:"reorderThreshold"`
	IsLowStock        bool   `json:"isLowStock"`
	IsDiscontinued    bool   `json:"isDiscontinued"`
	UpdatedAtUTC      string `json:"updatedAtUtc"`
}

type StockMovementResponse struct {
	ID            string `json:"id"`
	ProductID     string `json:"productId"`
	SKU           string `json:"sku"`
	MovementType  string `json:"movementType"`
	QuantityDelta int    `json:"quantityDelta"`
	Reference     string `json:"reference"`
	OccurredAtUTC string `json:"occurredAtUtc"`
}

type ReserveOrderStockLine struct {
	ProductID   uuid.UUID
	SKU         string
	ProductName string
	Quantity    int
}

// Store abstracts transactional write persistence + read projections in the inventory schema.
type Store interface {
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

type Service struct {
	store    Store
	clock    application.Clock
	eventBus application.EventBus
}

func NewService(store Store, clock application.Clock, eventBus application.EventBus) *Service {
	return &Service{
		store:    store,
		clock:    clock,
		eventBus: eventBus,
	}
}

func (s *Service) ProvisionStockItem(ctx context.Context, productID uuid.UUID, sku, productName string, initialQty, reorderThreshold int) error {
	existing, err := s.store.GetByProductID(ctx, productID)
	if err != nil {
		return err
	}
	if existing != nil {
		return nil
	}
	item, mv := invdomain.ProvisionStockItem(productID, sku, productName, initialQty, reorderThreshold, s.clock.NowUTC())
	return s.store.InsertProvisionedStock(ctx, item, mv)
}

func (s *Service) RestockItem(ctx context.Context, productID uuid.UUID, quantity int, reference string) (domain.Result[struct{}], error) {
	var verrs []domain.Error
	if productID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("ProductId.Invalid", "ProductId is required."))
	}
	if quantity <= 0 {
		verrs = append(verrs, domain.NewValidationFieldError("Quantity.Invalid", "Quantity must be greater than zero."))
	}
	if len(reference) > 250 {
		verrs = append(verrs, domain.NewValidationFieldError("Reference.Invalid", "Reference must not exceed 250 characters."))
	}
	if len(verrs) > 0 {
		return domain.FailureUnit(domain.NewValidation(verrs...)), nil
	}

	var outRes domain.Result[struct{}]
	err := s.store.ExecuteInTx(ctx, func(txCtx context.Context) error {
		locked, err := s.store.GetByProductIDsForUpdate(txCtx, []uuid.UUID{productID})
		if err != nil {
			return err
		}
		item := locked[productID]
		if item == nil {
			outRes = domain.FailureUnit(invdomain.ErrStockItemNotFound(productID))
			return nil
		}

		mvRes := item.Restock(quantity, reference, s.clock.NowUTC())
		if mvRes.IsFailure() {
			outRes = domain.FailureUnit(mvRes.Error())
			return nil
		}
		mv := mvRes.Value()
		if err := s.store.SaveStockMutation(txCtx, item, &mv); err != nil {
			return err
		}
		outRes = domain.SuccessUnit()
		return nil
	})
	return outRes, err
}

func (s *Service) AdjustStock(ctx context.Context, productID uuid.UUID, quantityDelta int, reorderThreshold *int, reason string) (domain.Result[struct{}], error) {
	var verrs []domain.Error
	if productID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("ProductId.Invalid", "ProductId is required."))
	}
	if strings.TrimSpace(reason) == "" || len(strings.TrimSpace(reason)) > 250 {
		verrs = append(verrs, domain.NewValidationFieldError("Reason.Invalid", "Reason is required and must not exceed 250 characters."))
	}
	if len(verrs) > 0 {
		return domain.FailureUnit(domain.NewValidation(verrs...)), nil
	}

	var outRes domain.Result[struct{}]
	err := s.store.ExecuteInTx(ctx, func(txCtx context.Context) error {
		locked, err := s.store.GetByProductIDsForUpdate(txCtx, []uuid.UUID{productID})
		if err != nil {
			return err
		}
		item := locked[productID]
		if item == nil {
			outRes = domain.FailureUnit(invdomain.ErrStockItemNotFound(productID))
			return nil
		}

		mvRes := item.Adjust(quantityDelta, reorderThreshold, reason, s.clock.NowUTC())
		if mvRes.IsFailure() {
			outRes = domain.FailureUnit(mvRes.Error())
			return nil
		}
		mv := mvRes.Value()
		if err := s.store.SaveStockMutation(txCtx, item, &mv); err != nil {
			return err
		}
		outRes = domain.SuccessUnit()
		return nil
	})
	return outRes, err
}

func distinctSortedUUIDs(lines []ReserveOrderStockLine) []uuid.UUID {
	seen := make(map[uuid.UUID]struct{}, len(lines))
	out := make([]uuid.UUID, 0, len(lines))
	for _, l := range lines {
		if _, ok := seen[l.ProductID]; !ok {
			seen[l.ProductID] = struct{}{}
			out = append(out, l.ProductID)
		}
	}
	sort.Slice(out, func(i, j int) bool {
		return bytes.Compare(out[i][:], out[j][:]) < 0
	})
	return out
}

func (s *Service) ReserveOrderStock(
	ctx context.Context,
	orderID uuid.UUID,
	orderNumber, recipientName, street, city, country, postal string,
	lines []ReserveOrderStockLine,
) error {
	return s.store.ExecuteInTx(ctx, func(txCtx context.Context) error {
		existing, err := s.store.GetReservationByOrderID(txCtx, orderID)
		if err != nil {
			return err
		}
		if existing != nil {
			return nil
		}

		now := s.clock.NowUTC()
		sortedIDs := distinctSortedUUIDs(lines)
		locked, err := s.store.GetByProductIDsForUpdate(txCtx, sortedIDs)
		if err != nil {
			return err
		}

		var shortages []string
		for _, line := range lines {
			stockItem, ok := locked[line.ProductID]
			if !ok || stockItem == nil {
				shortages = append(shortages, fmt.Sprintf("SKU '%s' has not been provisioned in warehouse inventory.", line.SKU))
				continue
			}
			if stockItem.AvailableQuantity() < line.Quantity {
				shortages = append(shortages, fmt.Sprintf("SKU '%s' requested %d but only %d available.", line.SKU, line.Quantity, stockItem.AvailableQuantity()))
			}
		}

		if len(shortages) > 0 {
			rejected := invdomain.CreateRejectedReservation(
				orderID,
				orderNumber,
				recipientName,
				street,
				city,
				country,
				postal,
				strings.Join(shortages, " "),
				now,
			)
			return s.store.SaveReservationBatch(txCtx, nil, nil, rejected, true)
		}

		mutated := make([]*invdomain.StockItem, 0, len(lines))
		movements := make([]invdomain.StockMovement, 0, len(lines))
		snapshots := make([]invdomain.ReservedLineSnapshot, 0, len(lines))

		for _, line := range lines {
			stockItem := locked[line.ProductID]
			mvRes := stockItem.Reserve(line.Quantity, orderNumber, now)
			if mvRes.IsFailure() {
				return fmt.Errorf("reserve invariant error: %s", mvRes.Error().Error())
			}
			mutated = append(mutated, stockItem)
			movements = append(movements, mvRes.Value())
			snapshots = append(snapshots, invdomain.ReservedLineSnapshot{
				ProductID:   line.ProductID,
				SKU:         stockItem.SKU,
				ProductName: stockItem.ProductName,
				Quantity:    line.Quantity,
			})
		}

		reservation := invdomain.CreateReservedReservation(
			orderID,
			orderNumber,
			recipientName,
			street,
			city,
			country,
			postal,
			snapshots,
			now,
		)
		return s.store.SaveReservationBatch(txCtx, mutated, movements, reservation, true)
	})
}

func (s *Service) ReleaseOrderStock(ctx context.Context, orderID uuid.UUID, orderNumber string) error {
	return s.store.ExecuteInTx(ctx, func(txCtx context.Context) error {
		reservation, err := s.store.GetReservationByOrderID(txCtx, orderID)
		if err != nil {
			return err
		}
		if reservation == nil || reservation.Status != invdomain.ReservationStatusReserved {
			return nil
		}

		lines := make([]ReserveOrderStockLine, 0, len(reservation.Lines))
		for _, l := range reservation.Lines {
			lines = append(lines, ReserveOrderStockLine{ProductID: l.ProductID})
		}
		locked, err := s.store.GetByProductIDsForUpdate(txCtx, distinctSortedUUIDs(lines))
		if err != nil {
			return err
		}

		now := s.clock.NowUTC()
		if !reservation.MarkReleased(now) {
			return nil
		}

		var mutated []*invdomain.StockItem
		var movements []invdomain.StockMovement
		for _, line := range reservation.Lines {
			if stockItem, ok := locked[line.ProductID]; ok && stockItem != nil {
				mv := stockItem.ReleaseReservation(line.Quantity, orderNumber, now)
				mutated = append(mutated, stockItem)
				movements = append(movements, mv)
			}
		}

		return s.store.SaveReservationBatch(txCtx, mutated, movements, reservation, false)
	})
}

func (s *Service) CommitDispatchedStock(ctx context.Context, orderID uuid.UUID, shipmentNumber string) error {
	return s.store.ExecuteInTx(ctx, func(txCtx context.Context) error {
		reservation, err := s.store.GetReservationByOrderID(txCtx, orderID)
		if err != nil {
			return err
		}
		if reservation == nil || reservation.Status != invdomain.ReservationStatusReserved {
			return nil
		}

		lines := make([]ReserveOrderStockLine, 0, len(reservation.Lines))
		for _, l := range reservation.Lines {
			lines = append(lines, ReserveOrderStockLine{ProductID: l.ProductID})
		}
		locked, err := s.store.GetByProductIDsForUpdate(txCtx, distinctSortedUUIDs(lines))
		if err != nil {
			return err
		}

		now := s.clock.NowUTC()
		if !reservation.MarkCommitted(now) {
			return nil
		}

		var mutated []*invdomain.StockItem
		var movements []invdomain.StockMovement
		for _, line := range reservation.Lines {
			if stockItem, ok := locked[line.ProductID]; ok && stockItem != nil {
				mv := stockItem.CommitDispatch(line.Quantity, shipmentNumber, now)
				mutated = append(mutated, stockItem)
				movements = append(movements, mv)
			}
		}

		return s.store.SaveReservationBatch(txCtx, mutated, movements, reservation, false)
	})
}

func (s *Service) MarkStockDiscontinued(ctx context.Context, productID uuid.UUID) error {
	return s.store.ExecuteInTx(ctx, func(txCtx context.Context) error {
		locked, err := s.store.GetByProductIDsForUpdate(txCtx, []uuid.UUID{productID})
		if err != nil {
			return err
		}
		item := locked[productID]
		if item == nil {
			return nil
		}
		item.MarkDiscontinued(s.clock.NowUTC())
		return s.store.SaveStockMutation(txCtx, item, nil)
	})
}

func (s *Service) GetStockItems(ctx context.Context, lowStockOnly bool) (domain.Result[[]StockItemResponse], error) {
	items, err := s.store.QueryStockItems(ctx, lowStockOnly)
	if err != nil {
		return domain.Result[[]StockItemResponse]{}, err
	}
	if items == nil {
		items = make([]StockItemResponse, 0)
	}
	return domain.Success(items), nil
}

func (s *Service) GetStockByProduct(ctx context.Context, productID uuid.UUID) (domain.Result[StockItemResponse], error) {
	item, err := s.store.QueryStockByProductID(ctx, productID)
	if err != nil {
		return domain.Result[StockItemResponse]{}, err
	}
	if item == nil {
		return domain.Failure[StockItemResponse](invdomain.ErrStockItemNotFound(productID)), nil
	}
	return domain.Success(*item), nil
}

func (s *Service) GetStockMovements(ctx context.Context, productID *uuid.UUID, limit int) (domain.Result[[]StockMovementResponse], error) {
	if limit < 1 {
		limit = 1
	}
	if limit > 200 {
		limit = 200
	}
	items, err := s.store.QueryStockMovements(ctx, productID, limit)
	if err != nil {
		return domain.Result[[]StockMovementResponse]{}, err
	}
	if items == nil {
		items = make([]StockMovementResponse, 0)
	}
	return domain.Success(items), nil
}

// Outbox DomainEvent -> IntegrationEvent handlers

func (s *Service) HandleOrderStockReservedDomainEvent(ctx context.Context, evt invdomain.OrderStockReservedDomainEvent) error {
	lines := make([]invie.ReservedOrderLineContract, 0, len(evt.ReservedItems))
	for _, i := range evt.ReservedItems {
		lines = append(lines, invie.ReservedOrderLineContract{
			ProductID:   i.ProductID,
			SKU:         i.SKU,
			ProductName: i.ProductName,
			Quantity:    i.Quantity,
		})
	}
	return s.eventBus.Publish(ctx, invie.OrderStockReservedIntegrationEvent{
		ID:                 evt.ID,
		OccurredAtUTC:      evt.OccurredAtUTC,
		OrderID:            evt.OrderID,
		OrderNumber:        evt.OrderNumber,
		RecipientName:      evt.RecipientName,
		ShippingStreet:     evt.ShippingStreet,
		ShippingCity:       evt.ShippingCity,
		ShippingCountry:    evt.ShippingCountry,
		ShippingPostalCode: evt.ShippingPostalCode,
		ReservedItems:      lines,
	})
}

func (s *Service) HandleOrderStockRejectedDomainEvent(ctx context.Context, evt invdomain.OrderStockRejectedDomainEvent) error {
	return s.eventBus.Publish(ctx, invie.OrderStockRejectedIntegrationEvent{
		ID:            evt.ID,
		OccurredAtUTC: evt.OccurredAtUTC,
		OrderID:       evt.OrderID,
		OrderNumber:   evt.OrderNumber,
		Reason:        evt.Reason,
	})
}

func (s *Service) HandleLowStockDetectedDomainEvent(ctx context.Context, evt invdomain.LowStockDetectedDomainEvent) error {
	return s.eventBus.Publish(ctx, invie.LowStockDetectedIntegrationEvent{
		ID:                evt.ID,
		OccurredAtUTC:     evt.OccurredAtUTC,
		ProductID:         evt.ProductID,
		SKU:               evt.SKU,
		ProductName:       evt.ProductName,
		AvailableQuantity: evt.AvailableQuantity,
		ReorderThreshold:  evt.ReorderThreshold,
	})
}

// Inbound IntegrationEvent handlers

func (s *Service) OnProductPublished(ctx context.Context, evt catie.ProductPublishedIntegrationEvent) error {
	return s.ProvisionStockItem(ctx, evt.ProductID, evt.SKU, evt.Name, evt.InitialStockQuantity, evt.ReorderThreshold)
}

func (s *Service) OnProductDiscontinued(ctx context.Context, evt catie.ProductDiscontinuedIntegrationEvent) error {
	return s.MarkStockDiscontinued(ctx, evt.ProductID)
}

func (s *Service) OnOrderPlaced(ctx context.Context, evt ordie.OrderPlacedIntegrationEvent) error {
	lines := make([]ReserveOrderStockLine, 0, len(evt.Items))
	for _, i := range evt.Items {
		lines = append(lines, ReserveOrderStockLine{
			ProductID:   i.ProductID,
			SKU:         i.SKU,
			ProductName: i.ProductName,
			Quantity:    i.Quantity,
		})
	}
	return s.ReserveOrderStock(
		ctx,
		evt.OrderID,
		evt.OrderNumber,
		evt.CustomerName,
		evt.ShippingStreet,
		evt.ShippingCity,
		evt.ShippingCountry,
		evt.ShippingPostalCode,
		lines,
	)
}

func (s *Service) OnOrderCancelled(ctx context.Context, evt ordie.OrderCancelledIntegrationEvent) error {
	return s.ReleaseOrderStock(ctx, evt.OrderID, evt.OrderNumber)
}

func (s *Service) OnShipmentDispatched(ctx context.Context, evt shpie.ShipmentDispatchedIntegrationEvent) error {
	return s.CommitDispatchedStock(ctx, evt.OrderID, evt.ShipmentNumber)
}
