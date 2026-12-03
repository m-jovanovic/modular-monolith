package application

import (
	"context"
	"regexp"
	"strings"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	catdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/domain"
	catie "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/integrationevents"
)

var slugAndSKURegex = regexp.MustCompile(`^[a-zA-Z0-9-]+$`)

type CategoryResponse struct {
	ID           string `json:"id"`
	Slug         string `json:"slug"`
	Name         string `json:"name"`
	Description  string `json:"description"`
	ProductCount int    `json:"productCount"`
	CreatedAtUTC string `json:"createdAtUtc"`
}

type ProductResponse struct {
	ID                   string  `json:"id"`
	CategoryID           string  `json:"categoryId"`
	CategoryName         string  `json:"categoryName"`
	SKU                  string  `json:"sku"`
	Name                 string  `json:"name"`
	Description          string  `json:"description"`
	UnitPrice            float64 `json:"unitPrice"`
	Currency             string  `json:"currency"`
	WeightGrams          int     `json:"weightGrams"`
	InitialStockQuantity int     `json:"initialStockQuantity"`
	ReorderThreshold     int     `json:"reorderThreshold"`
	Status               string  `json:"status"`
	CreatedAtUTC         string  `json:"createdAtUtc"`
	UpdatedAtUTC         string  `json:"updatedAtUtc"`
}

type Store interface {
	CategoryExistsBySlug(ctx context.Context, slug string) (bool, error)
	GetCategoryByID(ctx context.Context, id uuid.UUID) (*catdomain.Category, error)
	InsertCategory(ctx context.Context, cat *catdomain.Category) error
	QueryCategories(ctx context.Context) ([]CategoryResponse, error)

	ProductExistsBySKU(ctx context.Context, sku string) (bool, error)
	GetProductByID(ctx context.Context, id uuid.UUID) (*catdomain.Product, error)
	InsertProduct(ctx context.Context, p *catdomain.Product) error
	SaveProduct(ctx context.Context, p *catdomain.Product) error
	QueryProductByID(ctx context.Context, id uuid.UUID) (*ProductResponse, error)
	SearchProducts(ctx context.Context, search string, categoryID *uuid.UUID, status string, page, pageSize int) (application.PagedList[ProductResponse], error)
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

type CreateCategoryCommand struct {
	Slug        string
	Name        string
	Description string
}

func (s *Service) CreateCategory(ctx context.Context, cmd CreateCategoryCommand) (domain.Result[uuid.UUID], error) {
	var verrs []domain.Error
	slugTrim := strings.TrimSpace(cmd.Slug)
	if slugTrim == "" || len(slugTrim) > 80 || !slugAndSKURegex.MatchString(slugTrim) {
		verrs = append(verrs, domain.NewValidationFieldError("Slug.Invalid", "Slug is required, up to 80 characters, matching ^[a-zA-Z0-9-]+$."))
	}
	if strings.TrimSpace(cmd.Name) == "" || len(strings.TrimSpace(cmd.Name)) > 120 {
		verrs = append(verrs, domain.NewValidationFieldError("Name.Invalid", "Category name is required and must not exceed 120 characters."))
	}
	if len(cmd.Description) > 500 {
		verrs = append(verrs, domain.NewValidationFieldError("Description.Invalid", "Description must not exceed 500 characters."))
	}
	if len(verrs) > 0 {
		return domain.Failure[uuid.UUID](domain.NewValidation(verrs...)), nil
	}

	normSlug := strings.ToLower(slugTrim)
	exists, err := s.store.CategoryExistsBySlug(ctx, normSlug)
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	if exists {
		return domain.Failure[uuid.UUID](catdomain.ErrCategorySlugExists), nil
	}

	res := catdomain.CreateCategory(normSlug, cmd.Name, cmd.Description, s.clock.NowUTC())
	if res.IsFailure() {
		return domain.Failure[uuid.UUID](res.Error()), nil
	}
	if err := s.store.InsertCategory(ctx, res.Value()); err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	return domain.Success(res.Value().ID), nil
}

func (s *Service) GetCategories(ctx context.Context) (domain.Result[[]CategoryResponse], error) {
	cats, err := s.store.QueryCategories(ctx)
	if err != nil {
		return domain.Result[[]CategoryResponse]{}, err
	}
	if cats == nil {
		cats = make([]CategoryResponse, 0)
	}
	return domain.Success(cats), nil
}

type CreateProductCommand struct {
	CategoryID           uuid.UUID
	SKU                  string
	Name                 string
	Description          string
	UnitPrice            float64
	Currency             string
	WeightGrams          int
	InitialStockQuantity int
	ReorderThreshold     int
	PublishImmediately   bool
}

func (s *Service) CreateProduct(ctx context.Context, cmd CreateProductCommand) (domain.Result[uuid.UUID], error) {
	var verrs []domain.Error
	if cmd.CategoryID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("CategoryId.Invalid", "CategoryId is required."))
	}
	skuTrim := strings.TrimSpace(cmd.SKU)
	if skuTrim == "" || len(skuTrim) > 40 || !slugAndSKURegex.MatchString(skuTrim) {
		verrs = append(verrs, domain.NewValidationFieldError("Sku.Invalid", "SKU is required, up to 40 characters, matching ^[a-zA-Z0-9-]+$."))
	}
	if strings.TrimSpace(cmd.Name) == "" || len(strings.TrimSpace(cmd.Name)) > 200 {
		verrs = append(verrs, domain.NewValidationFieldError("Name.Invalid", "Product name is required and must not exceed 200 characters."))
	}
	if len(cmd.Description) > 2000 {
		verrs = append(verrs, domain.NewValidationFieldError("Description.Invalid", "Description must not exceed 2000 characters."))
	}
	if cmd.UnitPrice <= 0 {
		verrs = append(verrs, domain.NewValidationFieldError("UnitPrice.Invalid", "Unit price must be greater than zero."))
	}
	curTrim := strings.TrimSpace(cmd.Currency)
	if len(curTrim) != 3 {
		verrs = append(verrs, domain.NewValidationFieldError("Currency.Invalid", "Currency must be a 3-letter ISO code."))
	}
	if cmd.WeightGrams <= 0 {
		verrs = append(verrs, domain.NewValidationFieldError("WeightGrams.Invalid", "WeightGrams must be greater than zero."))
	}
	if cmd.InitialStockQuantity < 0 {
		verrs = append(verrs, domain.NewValidationFieldError("InitialStockQuantity.Invalid", "InitialStockQuantity must be >= 0."))
	}
	if cmd.ReorderThreshold < 0 {
		verrs = append(verrs, domain.NewValidationFieldError("ReorderThreshold.Invalid", "ReorderThreshold must be >= 0."))
	}
	if len(verrs) > 0 {
		return domain.Failure[uuid.UUID](domain.NewValidation(verrs...)), nil
	}

	cat, err := s.store.GetCategoryByID(ctx, cmd.CategoryID)
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	if cat == nil {
		return domain.Failure[uuid.UUID](catdomain.ErrCategoryNotFound(cmd.CategoryID)), nil
	}

	normSKU := strings.ToUpper(skuTrim)
	dup, err := s.store.ProductExistsBySKU(ctx, normSKU)
	if err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	if dup {
		return domain.Failure[uuid.UUID](catdomain.ErrDuplicateSKU(normSKU)), nil
	}

	now := s.clock.NowUTC()
	draftRes := catdomain.CreateDraftProduct(
		cmd.CategoryID,
		normSKU,
		cmd.Name,
		cmd.Description,
		cmd.UnitPrice,
		curTrim,
		cmd.WeightGrams,
		cmd.InitialStockQuantity,
		cmd.ReorderThreshold,
		now,
	)
	if draftRes.IsFailure() {
		return domain.Failure[uuid.UUID](draftRes.Error()), nil
	}
	prod := draftRes.Value()

	if cmd.PublishImmediately {
		pubRes := prod.Publish(now)
		if pubRes.IsFailure() {
			return domain.Failure[uuid.UUID](pubRes.Error()), nil
		}
	}

	if err := s.store.InsertProduct(ctx, prod); err != nil {
		return domain.Result[uuid.UUID]{}, err
	}
	return domain.Success(prod.ID), nil
}

func (s *Service) PublishProduct(ctx context.Context, productID uuid.UUID) (domain.Result[struct{}], error) {
	if productID == uuid.Nil {
		return domain.FailureUnit(domain.NewValidation(
			domain.NewValidationFieldError("ProductId.Invalid", "ProductId is required."),
		)), nil
	}
	prod, err := s.store.GetProductByID(ctx, productID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if prod == nil {
		return domain.FailureUnit(catdomain.ErrProductNotFound(productID)), nil
	}
	res := prod.Publish(s.clock.NowUTC())
	if res.IsFailure() {
		return res, nil
	}
	if err := s.store.SaveProduct(ctx, prod); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}

type UpdateProductDetailsCommand struct {
	ProductID   uuid.UUID
	Name        string
	Description string
	WeightGrams int
}

func (s *Service) UpdateProductDetails(ctx context.Context, cmd UpdateProductDetailsCommand) (domain.Result[struct{}], error) {
	var verrs []domain.Error
	if cmd.ProductID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("ProductId.Invalid", "ProductId is required."))
	}
	if strings.TrimSpace(cmd.Name) == "" || len(strings.TrimSpace(cmd.Name)) > 200 {
		verrs = append(verrs, domain.NewValidationFieldError("Name.Invalid", "Name is required and up to 200 characters."))
	}
	if len(cmd.Description) > 2000 {
		verrs = append(verrs, domain.NewValidationFieldError("Description.Invalid", "Description must not exceed 2000 characters."))
	}
	if cmd.WeightGrams <= 0 {
		verrs = append(verrs, domain.NewValidationFieldError("WeightGrams.Invalid", "WeightGrams must be greater than zero."))
	}
	if len(verrs) > 0 {
		return domain.FailureUnit(domain.NewValidation(verrs...)), nil
	}

	prod, err := s.store.GetProductByID(ctx, cmd.ProductID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if prod == nil {
		return domain.FailureUnit(catdomain.ErrProductNotFound(cmd.ProductID)), nil
	}

	res := prod.UpdateDetails(cmd.Name, cmd.Description, cmd.WeightGrams, s.clock.NowUTC())
	if res.IsFailure() {
		return res, nil
	}
	if err := s.store.SaveProduct(ctx, prod); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}

func (s *Service) UpdateProductPrice(ctx context.Context, productID uuid.UUID, unitPrice float64) (domain.Result[struct{}], error) {
	var verrs []domain.Error
	if productID == uuid.Nil {
		verrs = append(verrs, domain.NewValidationFieldError("ProductId.Invalid", "ProductId is required."))
	}
	if unitPrice <= 0 {
		verrs = append(verrs, domain.NewValidationFieldError("UnitPrice.Invalid", "Unit price must be greater than zero."))
	}
	if len(verrs) > 0 {
		return domain.FailureUnit(domain.NewValidation(verrs...)), nil
	}

	prod, err := s.store.GetProductByID(ctx, productID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if prod == nil {
		return domain.FailureUnit(catdomain.ErrProductNotFound(productID)), nil
	}

	res := prod.UpdatePrice(unitPrice, s.clock.NowUTC())
	if res.IsFailure() {
		return res, nil
	}
	if err := s.store.SaveProduct(ctx, prod); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}

func (s *Service) DiscontinueProduct(ctx context.Context, productID uuid.UUID) (domain.Result[struct{}], error) {
	if productID == uuid.Nil {
		return domain.FailureUnit(domain.NewValidation(
			domain.NewValidationFieldError("ProductId.Invalid", "ProductId is required."),
		)), nil
	}
	prod, err := s.store.GetProductByID(ctx, productID)
	if err != nil {
		return domain.Result[struct{}]{}, err
	}
	if prod == nil {
		return domain.FailureUnit(catdomain.ErrProductNotFound(productID)), nil
	}
	res := prod.Discontinue(s.clock.NowUTC())
	if res.IsFailure() {
		return res, nil
	}
	if err := s.store.SaveProduct(ctx, prod); err != nil {
		return domain.Result[struct{}]{}, err
	}
	return domain.SuccessUnit(), nil
}

func (s *Service) GetProductByID(ctx context.Context, productID uuid.UUID) (domain.Result[ProductResponse], error) {
	resp, err := s.store.QueryProductByID(ctx, productID)
	if err != nil {
		return domain.Result[ProductResponse]{}, err
	}
	if resp == nil {
		return domain.Failure[ProductResponse](catdomain.ErrProductNotFound(productID)), nil
	}
	return domain.Success(*resp), nil
}

func (s *Service) SearchProducts(ctx context.Context, search string, categoryID *uuid.UUID, status string, page, pageSize int) (domain.Result[application.PagedList[ProductResponse]], error) {
	if page < 1 {
		page = 1
	}
	if pageSize < 1 {
		pageSize = 1
	}
	if pageSize > 100 {
		pageSize = 100
	}
	paged, err := s.store.SearchProducts(ctx, search, categoryID, status, page, pageSize)
	if err != nil {
		return domain.Result[application.PagedList[ProductResponse]]{}, err
	}
	return domain.Success(paged), nil
}

func (s *Service) HandleProductPublishedDomainEvent(ctx context.Context, evt catdomain.ProductPublishedDomainEvent) error {
	return s.eventBus.Publish(ctx, catie.ProductPublishedIntegrationEvent{
		ID:                   evt.ID,
		OccurredAtUTC:        evt.OccurredAtUTC,
		ProductID:            evt.ProductID,
		SKU:                  evt.SKU,
		Name:                 evt.Name,
		UnitPrice:            evt.UnitPrice,
		Currency:             evt.Currency,
		InitialStockQuantity: evt.InitialStockQuantity,
		ReorderThreshold:     evt.ReorderThreshold,
	})
}

func (s *Service) HandleProductPriceUpdatedDomainEvent(ctx context.Context, evt catdomain.ProductPriceUpdatedDomainEvent) error {
	return s.eventBus.Publish(ctx, catie.ProductPriceUpdatedIntegrationEvent{
		ID:                evt.ID,
		OccurredAtUTC:     evt.OccurredAtUTC,
		ProductID:         evt.ProductID,
		SKU:               evt.SKU,
		PreviousUnitPrice: evt.PreviousUnitPrice,
		NewUnitPrice:      evt.NewUnitPrice,
		Currency:          evt.Currency,
	})
}

func (s *Service) HandleProductDiscontinuedDomainEvent(ctx context.Context, evt catdomain.ProductDiscontinuedDomainEvent) error {
	return s.eventBus.Publish(ctx, catie.ProductDiscontinuedIntegrationEvent{
		ID:            evt.ID,
		OccurredAtUTC: evt.OccurredAtUTC,
		ProductID:     evt.ProductID,
		SKU:           evt.SKU,
	})
}
