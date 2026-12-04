package application

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application/abstractions"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application/categories/createcategory"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application/categories/getcategories"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application/products/createproduct"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application/products/discontinueproduct"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application/products/getproductbyid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application/products/publishproduct"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application/products/searchproducts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application/products/updateproductdetails"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application/products/updateproductprice"
	catdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/domain"
)

type (
	Store                       = abstractions.Store
	CategoryResponse            = getcategories.CategoryResponse
	ProductResponse             = getproductbyid.ProductResponse
	CreateCategoryCommand       = createcategory.Command
	GetCategoriesQuery          = getcategories.Query
	CreateProductCommand        = createproduct.Command
	PublishProductCommand       = publishproduct.Command
	UpdateProductDetailsCommand = updateproductdetails.Command
	UpdateProductPriceCommand   = updateproductprice.Command
	DiscontinueProductCommand   = discontinueproduct.Command
	GetProductByIDQuery         = getproductbyid.Query
	SearchProductsQuery         = searchproducts.Query
)

type Service struct {
	createCategory          *createcategory.Handler
	getCategories           *getcategories.Handler
	createProduct           *createproduct.Handler
	publishProduct          *publishproduct.Handler
	productPublishedHandler *publishproduct.DomainEventHandler
	updateProductDetails    *updateproductdetails.Handler
	updateProductPrice      *updateproductprice.Handler
	priceUpdatedHandler     *updateproductprice.DomainEventHandler
	discontinueProduct      *discontinueproduct.Handler
	discontinuedHandler     *discontinueproduct.DomainEventHandler
	getProductByID          *getproductbyid.Handler
	searchProducts          *searchproducts.Handler
}

func NewService(store Store, clock application.Clock, eventBus application.EventBus) *Service {
	return &Service{
		createCategory:          createcategory.NewHandler(store, clock),
		getCategories:           getcategories.NewHandler(store),
		createProduct:           createproduct.NewHandler(store, clock),
		publishProduct:          publishproduct.NewHandler(store, clock),
		productPublishedHandler: publishproduct.NewDomainEventHandler(eventBus),
		updateProductDetails:    updateproductdetails.NewHandler(store, clock),
		updateProductPrice:      updateproductprice.NewHandler(store, clock),
		priceUpdatedHandler:     updateproductprice.NewDomainEventHandler(eventBus),
		discontinueProduct:      discontinueproduct.NewHandler(store, clock),
		discontinuedHandler:     discontinueproduct.NewDomainEventHandler(eventBus),
		getProductByID:          getproductbyid.NewHandler(store),
		searchProducts:          searchproducts.NewHandler(store),
	}
}

func (s *Service) CreateCategory(ctx context.Context, cmd CreateCategoryCommand) (domain.Result[uuid.UUID], error) {
	return s.createCategory.Handle(ctx, cmd)
}

func (s *Service) GetCategories(ctx context.Context) (domain.Result[[]CategoryResponse], error) {
	return s.getCategories.Handle(ctx, getcategories.Query{})
}

func (s *Service) CreateProduct(ctx context.Context, cmd CreateProductCommand) (domain.Result[uuid.UUID], error) {
	return s.createProduct.Handle(ctx, cmd)
}

func (s *Service) PublishProduct(ctx context.Context, productID uuid.UUID) (domain.Result[struct{}], error) {
	return s.publishProduct.Handle(ctx, publishproduct.Command{ProductID: productID})
}

func (s *Service) UpdateProductDetails(ctx context.Context, cmd UpdateProductDetailsCommand) (domain.Result[struct{}], error) {
	return s.updateProductDetails.Handle(ctx, cmd)
}

func (s *Service) UpdateProductPrice(ctx context.Context, productID uuid.UUID, unitPrice float64) (domain.Result[struct{}], error) {
	return s.updateProductPrice.Handle(ctx, updateproductprice.Command{ProductID: productID, UnitPrice: unitPrice})
}

func (s *Service) DiscontinueProduct(ctx context.Context, productID uuid.UUID) (domain.Result[struct{}], error) {
	return s.discontinueProduct.Handle(ctx, discontinueproduct.Command{ProductID: productID})
}

func (s *Service) GetProductByID(ctx context.Context, productID uuid.UUID) (domain.Result[ProductResponse], error) {
	return s.getProductByID.Handle(ctx, getproductbyid.Query{ProductID: productID})
}

func (s *Service) SearchProducts(ctx context.Context, search string, categoryID *uuid.UUID, status string, page, pageSize int) (domain.Result[application.PagedList[ProductResponse]], error) {
	return s.searchProducts.Handle(ctx, searchproducts.Query{
		Search:     search,
		CategoryID: categoryID,
		Status:     status,
		Page:       page,
		PageSize:   pageSize,
	})
}

func (s *Service) HandleProductPublishedDomainEvent(ctx context.Context, evt catdomain.ProductPublishedDomainEvent) error {
	return s.productPublishedHandler.Handle(ctx, evt)
}

func (s *Service) HandleProductPriceUpdatedDomainEvent(ctx context.Context, evt catdomain.ProductPriceUpdatedDomainEvent) error {
	return s.priceUpdatedHandler.Handle(ctx, evt)
}

func (s *Service) HandleProductDiscontinuedDomainEvent(ctx context.Context, evt catdomain.ProductDiscontinuedDomainEvent) error {
	return s.discontinuedHandler.Handle(ctx, evt)
}
