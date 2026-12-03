package domain

import (
	"fmt"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
)

type ProductStatus string

const (
	ProductStatusDraft        ProductStatus = "Draft"
	ProductStatusActive       ProductStatus = "Active"
	ProductStatusDiscontinued ProductStatus = "Discontinued"
)

const (
	EventTypeProductPublished    = "ProductPublishedDomainEvent"
	EventTypeProductPriceUpdated = "ProductPriceUpdatedDomainEvent"
	EventTypeProductDiscontinued = "ProductDiscontinuedDomainEvent"
)

type ProductPublishedDomainEvent struct {
	domain.BaseDomainEvent
	ProductID            uuid.UUID `json:"productId"`
	SKU                  string    `json:"sku"`
	Name                 string    `json:"name"`
	UnitPrice            float64   `json:"unitPrice"`
	Currency             string    `json:"currency"`
	InitialStockQuantity int       `json:"initialStockQuantity"`
	ReorderThreshold     int       `json:"reorderThreshold"`
}

type ProductPriceUpdatedDomainEvent struct {
	domain.BaseDomainEvent
	ProductID         uuid.UUID `json:"productId"`
	SKU               string    `json:"sku"`
	PreviousUnitPrice float64   `json:"previousUnitPrice"`
	NewUnitPrice      float64   `json:"newUnitPrice"`
	Currency          string    `json:"currency"`
}

type ProductDiscontinuedDomainEvent struct {
	domain.BaseDomainEvent
	ProductID uuid.UUID `json:"productId"`
	SKU       string    `json:"sku"`
}

func ErrCategoryNotFound(id uuid.UUID) domain.Error {
	return domain.NewNotFound("Catalog.CategoryNotFound", fmt.Sprintf("Category '%s' was not found.", id))
}

func ErrProductNotFound(id uuid.UUID) domain.Error {
	return domain.NewNotFound("Catalog.ProductNotFound", fmt.Sprintf("Product '%s' was not found.", id))
}

func ErrDuplicateSKU(sku string) domain.Error {
	return domain.NewConflict("Catalog.DuplicateSku", fmt.Sprintf("A product with SKU '%s' already exists.", sku))
}

var (
	ErrCategorySlugExists          = domain.NewConflict("Catalog.CategorySlugExists", "A category with the same slug already exists.")
	ErrNonPositivePrice            = domain.NewProblem("Catalog.NonPositivePrice", "Unit price must be greater than zero.")
	ErrCannotPublishDiscontinued   = domain.NewProblem("Catalog.CannotPublishDiscontinued", "A discontinued product cannot be republished.")
	ErrProductAlreadyPublished     = domain.NewConflict("Catalog.AlreadyPublished", "Product is already active in the catalog.")
	ErrCannotModifyDiscontinued    = domain.NewProblem("Catalog.ProductDiscontinued", "Discontinued products cannot be modified.")
	ErrProductNotActiveDiscontinue = domain.NewProblem("Catalog.NotActive", "Only active or draft products can be discontinued.")
)

type Category struct {
	domain.Aggregate
	ID           uuid.UUID
	Slug         string
	Name         string
	Description  string
	CreatedAtUTC time.Time
}

func CreateCategory(slug, name, description string, now time.Time) domain.Result[*Category] {
	if strings.TrimSpace(slug) == "" || strings.TrimSpace(name) == "" {
		return domain.Failure[*Category](domain.NewProblem("Catalog.InvalidCategory", "Category slug and name are required."))
	}
	return domain.Success(&Category{
		ID:           uuid.New(),
		Slug:         strings.ToLower(strings.TrimSpace(slug)),
		Name:         strings.TrimSpace(name),
		Description:  strings.TrimSpace(description),
		CreatedAtUTC: now.UTC(),
	})
}

type Product struct {
	domain.Aggregate
	ID                   uuid.UUID
	CategoryID           uuid.UUID
	SKU                  string
	Name                 string
	Description          string
	UnitPrice            float64
	Currency             string
	WeightGrams          int
	InitialStockQuantity int
	ReorderThreshold     int
	Status               ProductStatus
	CreatedAtUTC         time.Time
	UpdatedAtUTC         time.Time
}

func CreateDraftProduct(
	categoryID uuid.UUID,
	sku, name, description string,
	unitPrice float64,
	currency string,
	weightGrams, initialStockQty, reorderThreshold int,
	now time.Time,
) domain.Result[*Product] {
	if unitPrice <= 0 {
		return domain.Failure[*Product](ErrNonPositivePrice)
	}
	cur := strings.ToUpper(strings.TrimSpace(currency))
	if cur == "" {
		cur = "USD"
	}
	if weightGrams < 1 {
		weightGrams = 1
	}
	if initialStockQty < 0 {
		initialStockQty = 0
	}
	if reorderThreshold < 0 {
		reorderThreshold = 0
	}
	ts := now.UTC()
	return domain.Success(&Product{
		ID:                   uuid.New(),
		CategoryID:           categoryID,
		SKU:                  strings.ToUpper(strings.TrimSpace(sku)),
		Name:                 strings.TrimSpace(name),
		Description:          strings.TrimSpace(description),
		UnitPrice:            domain.RoundMoney(unitPrice),
		Currency:             cur,
		WeightGrams:          weightGrams,
		InitialStockQuantity: initialStockQty,
		ReorderThreshold:     reorderThreshold,
		Status:               ProductStatusDraft,
		CreatedAtUTC:         ts,
		UpdatedAtUTC:         ts,
	})
}

func (p *Product) Publish(now time.Time) domain.Result[struct{}] {
	if p.Status == ProductStatusDiscontinued {
		return domain.FailureUnit(ErrCannotPublishDiscontinued)
	}
	if p.Status == ProductStatusActive {
		return domain.FailureUnit(ErrProductAlreadyPublished)
	}
	if p.UnitPrice <= 0 {
		return domain.FailureUnit(ErrNonPositivePrice)
	}
	ts := now.UTC()
	p.Status = ProductStatusActive
	p.UpdatedAtUTC = ts
	p.Raise(ProductPublishedDomainEvent{
		BaseDomainEvent: domain.BaseDomainEvent{
			ID:            uuid.New(),
			OccurredAtUTC: ts,
			Type:          EventTypeProductPublished,
		},
		ProductID:            p.ID,
		SKU:                  p.SKU,
		Name:                 p.Name,
		UnitPrice:            p.UnitPrice,
		Currency:             p.Currency,
		InitialStockQuantity: p.InitialStockQuantity,
		ReorderThreshold:     p.ReorderThreshold,
	})
	return domain.SuccessUnit()
}

func (p *Product) UpdateDetails(name, description string, weightGrams int, now time.Time) domain.Result[struct{}] {
	if p.Status == ProductStatusDiscontinued {
		return domain.FailureUnit(ErrCannotModifyDiscontinued)
	}
	if weightGrams < 1 {
		weightGrams = 1
	}
	p.Name = strings.TrimSpace(name)
	p.Description = strings.TrimSpace(description)
	p.WeightGrams = weightGrams
	p.UpdatedAtUTC = now.UTC()
	return domain.SuccessUnit()
}

func (p *Product) UpdatePrice(newUnitPrice float64, now time.Time) domain.Result[struct{}] {
	if p.Status == ProductStatusDiscontinued {
		return domain.FailureUnit(ErrCannotModifyDiscontinued)
	}
	if newUnitPrice <= 0 {
		return domain.FailureUnit(ErrNonPositivePrice)
	}
	rounded := domain.RoundMoney(newUnitPrice)
	if p.UnitPrice == rounded {
		return domain.SuccessUnit()
	}
	prev := p.UnitPrice
	ts := now.UTC()
	p.UnitPrice = rounded
	p.UpdatedAtUTC = ts

	if p.Status == ProductStatusActive {
		p.Raise(ProductPriceUpdatedDomainEvent{
			BaseDomainEvent: domain.BaseDomainEvent{
				ID:            uuid.New(),
				OccurredAtUTC: ts,
				Type:          EventTypeProductPriceUpdated,
			},
			ProductID:         p.ID,
			SKU:               p.SKU,
			PreviousUnitPrice: prev,
			NewUnitPrice:      p.UnitPrice,
			Currency:          p.Currency,
		})
	}
	return domain.SuccessUnit()
}

func (p *Product) Discontinue(now time.Time) domain.Result[struct{}] {
	if p.Status == ProductStatusDiscontinued {
		return domain.FailureUnit(ErrProductNotActiveDiscontinue)
	}
	wasActive := p.Status == ProductStatusActive
	ts := now.UTC()
	p.Status = ProductStatusDiscontinued
	p.UpdatedAtUTC = ts

	if wasActive {
		p.Raise(ProductDiscontinuedDomainEvent{
			BaseDomainEvent: domain.BaseDomainEvent{
				ID:            uuid.New(),
				OccurredAtUTC: ts,
				Type:          EventTypeProductDiscontinued,
			},
			ProductID: p.ID,
			SKU:       p.SKU,
		})
	}
	return domain.SuccessUnit()
}
