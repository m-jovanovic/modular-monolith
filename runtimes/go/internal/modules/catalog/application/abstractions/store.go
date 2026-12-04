package abstractions

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application/categories/getcategories"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application/products/getproductbyid"
	catdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/domain"
)

type (
	CategoryResponse = getcategories.CategoryResponse
	ProductResponse  = getproductbyid.ProductResponse
)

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
