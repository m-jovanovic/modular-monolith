package placeorder

import (
	"context"
	"strings"
	"unicode/utf8"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/publicapi"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application/abstractions"
	orddomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/domain"
)

type Handler struct {
	store   abstractions.Store
	catalog publicapi.CatalogPublicAPI
	clock   application.Clock
}

func NewHandler(store abstractions.Store, catalog publicapi.CatalogPublicAPI, clock application.Clock) *Handler {
	return &Handler{store: store, catalog: catalog, clock: clock}
}

func (h *Handler) Handle(ctx context.Context, cmd Command) (domain.Result[uuid.UUID], error) {
	var verrs []domain.Error
	if cmd.CustomerID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("CustomerId.Invalid", "CustomerId is required."))
	}
	if utf8.RuneCountInString(strings.TrimSpace(cmd.RecipientName)) > 200 {
		verrs = append(verrs, domain.NewValidationFieldError("RecipientName.MaxLength", "Recipient name must be at most 200 characters."))
	}
	if strings.TrimSpace(cmd.ShippingStreet) == "" || len(strings.TrimSpace(cmd.ShippingStreet)) > 250 {
		verrs = append(verrs, domain.NewValidationFieldError("ShippingStreet.Invalid", "ShippingStreet is required and up to 250 characters."))
	}
	if strings.TrimSpace(cmd.ShippingCity) == "" || len(strings.TrimSpace(cmd.ShippingCity)) > 100 {
		verrs = append(verrs, domain.NewValidationFieldError("ShippingCity.Invalid", "ShippingCity is required and up to 100 characters."))
	}
	if strings.TrimSpace(cmd.ShippingCountry) == "" || len(strings.TrimSpace(cmd.ShippingCountry)) > 100 {
		verrs = append(verrs, domain.NewValidationFieldError("ShippingCountry.Invalid", "ShippingCountry is required and up to 100 characters."))
	}
	if strings.TrimSpace(cmd.ShippingPostalCode) == "" || len(strings.TrimSpace(cmd.ShippingPostalCode)) > 30 {
		verrs = append(verrs, domain.NewValidationFieldError("ShippingPostalCode.Invalid", "ShippingPostalCode is required and up to 30 characters."))
	}
	if len(cmd.Items) == 0 {
		verrs = append(verrs, domain.NewValidationFieldError("Items.Empty", "At least one order line item is required."))
	}
	for _, item := range cmd.Items {
		if item.ProductID == uuid.Nil {
			verrs = append(verrs, domain.NewValidationFieldError("Items.ProductId.Invalid", "ProductId is required."))
		}
		if item.Quantity <= 0 || item.Quantity > 10_000 {
			verrs = append(verrs, domain.NewValidationFieldError("Items.Quantity.Invalid", "Quantity must be between 1 and 10,000."))
		}
	}
	if len(verrs) > 0 {
		return domain.Failure[uuid.UUID](domain.NewValidation(verrs...)), nil
	}

	now := h.clock.NowUTC()
	customer, err := h.store.GetCustomerByID(ctx, cmd.CustomerID)
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}

	var fallbackCustomer *orddomain.Customer
	if customer == nil {
		if strings.TrimSpace(cmd.FallbackEmail) == "" {
			return domain.Failure[uuid.UUID](orddomain.ErrCustomerNotFound(cmd.CustomerID)), nil
		}
		fbName := strings.TrimSpace(cmd.RecipientName)
		if fbName == "" {
			fbName = strings.Split(cmd.FallbackEmail, "@")[0]
		}
		fallbackCustomer = orddomain.CreateCustomer(cmd.CustomerID, cmd.FallbackEmail, fbName, "", now)
		customer = fallbackCustomer
	}

	// Consolidate duplicate product lines preserving insertion order.
	consolidatedOrder := make([]uuid.UUID, 0, len(cmd.Items))
	qtyByProduct := make(map[uuid.UUID]int, len(cmd.Items))
	for _, item := range cmd.Items {
		if _, seen := qtyByProduct[item.ProductID]; !seen {
			consolidatedOrder = append(consolidatedOrder, item.ProductID)
		}
		qtyByProduct[item.ProductID] += item.Quantity
	}

	products, err := h.catalog.GetActiveProductsByIDs(ctx, consolidatedOrder)
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}

	snapshots := make([]orddomain.OrderLineSnapshot, 0, len(consolidatedOrder))
	orderCurrency := ""
	for _, pid := range consolidatedOrder {
		prod, ok := products[pid]
		if !ok {
			return domain.Failure[uuid.UUID](orddomain.ErrProductUnavailable(pid)), nil
		}
		if orderCurrency == "" {
			orderCurrency = prod.Currency
		} else if !strings.EqualFold(orderCurrency, prod.Currency) {
			return domain.Failure[uuid.UUID](orddomain.ErrMixedCurrencies), nil
		}
		snapshots = append(snapshots, orddomain.OrderLineSnapshot{
			ProductID:   prod.ProductID,
			SKU:         prod.SKU,
			ProductName: prod.Name,
			Quantity:    qtyByProduct[pid],
			UnitPrice:   prod.UnitPrice,
		})
	}
	if orderCurrency == "" {
		orderCurrency = "USD"
	}

	created := orddomain.CreateOrder(
		customer.ID,
		customer.FullName(),
		cmd.RecipientName,
		customer.Email,
		cmd.ShippingStreet,
		cmd.ShippingCity,
		cmd.ShippingCountry,
		cmd.ShippingPostalCode,
		orderCurrency,
		snapshots,
		now,
	)
	if created.IsFailure() {
		return domain.Failure[uuid.UUID](created.Error()), nil
	}

	if err := h.store.InsertOrderWithOptionalCustomer(ctx, fallbackCustomer, created.Value()); err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	return domain.Success(created.Value().ID), nil
}
