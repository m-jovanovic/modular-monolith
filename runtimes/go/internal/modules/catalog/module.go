// Package catalog is the Catalog module: categories, SKUs, pricing and product lifecycle.
package catalog

import (
	"context"
	"net/http"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/infrastructure"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/database"
	catdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/features"
)

const SchemaName = database.SchemaName

func Migrate(ctx context.Context, pool *pgxpool.Pool) error {
	return database.Migrate(ctx, pool)
}

// Module holds the catalog use case handlers, its public API and the outbox processor.
type Module struct {
	Outbox    *infrastructure.OutboxProcessor
	PublicAPI *features.CatalogPublicAPI

	createCategory       *features.CreateCategoryHandler
	getCategories        *features.GetCategoriesHandler
	createProduct        *features.CreateProductHandler
	publishProduct       *features.PublishProductHandler
	updateProductDetails *features.UpdateProductDetailsHandler
	updateProductPrice   *features.UpdateProductPriceHandler
	discontinueProduct   *features.DiscontinueProductHandler
	getProductByID       *features.GetProductByIDHandler
	searchProducts       *features.SearchProductsHandler
}

// New wires the catalog handlers and builds its outbox processor.
func New(
	pool *pgxpool.Pool,
	clock application.Clock,
	eventBus application.EventBus,
	tracer application.SpanRecorder,
) *Module {
	signal := infrastructure.NewOutboxSignal()
	db := database.NewDB(pool, signal)

	domainEventHandlers := map[string][]infrastructure.DomainEventDispatcher{
		catdomain.EventTypeProductPublished: {
			infrastructure.DomainEventHandler("ProductPublishedDomainEventHandler", features.NewProductPublishedDomainEventHandler(eventBus).Handle),
		},
		catdomain.EventTypeProductPriceUpdated: {
			infrastructure.DomainEventHandler("ProductPriceUpdatedDomainEventHandler", features.NewProductPriceUpdatedDomainEventHandler(eventBus).Handle),
		},
		catdomain.EventTypeProductDiscontinued: {
			infrastructure.DomainEventHandler("ProductDiscontinuedDomainEventHandler", features.NewProductDiscontinuedDomainEventHandler(eventBus).Handle),
		},
	}

	return &Module{
		Outbox:               infrastructure.NewOutboxProcessor("Catalog", pool, database.OutboxQueries, signal, domainEventHandlers, tracer),
		PublicAPI:            features.NewCatalogPublicAPI(pool),
		createCategory:       features.NewCreateCategoryHandler(db, clock),
		getCategories:        features.NewGetCategoriesHandler(pool),
		createProduct:        features.NewCreateProductHandler(db, clock),
		publishProduct:       features.NewPublishProductHandler(db, clock),
		updateProductDetails: features.NewUpdateProductDetailsHandler(db, clock),
		updateProductPrice:   features.NewUpdateProductPriceHandler(db, clock),
		discontinueProduct:   features.NewDiscontinueProductHandler(db, clock),
		getProductByID:       features.NewGetProductByIDHandler(pool),
		searchProducts:       features.NewSearchProductsHandler(pool),
	}
}

// MapEndpoints registers the catalog HTTP endpoints. Browsing the catalog is anonymous.
func (m *Module) MapEndpoints(mux *http.ServeMux, guard *presentation.Guard) {
	mux.HandleFunc("GET /api/catalog/categories", features.GetCategoriesEndpoint(m.getCategories))
	mux.HandleFunc("POST /api/catalog/categories", guard.RequirePermission(features.PermCatalogModify, features.CreateCategoryEndpoint(m.createCategory)))
	mux.HandleFunc("GET /api/catalog/products", features.SearchProductsEndpoint(m.searchProducts))
	mux.HandleFunc("GET /api/catalog/products/{id}", features.GetProductByIDEndpoint(m.getProductByID))
	mux.HandleFunc("POST /api/catalog/products", guard.RequirePermission(features.PermCatalogModify, features.CreateProductEndpoint(m.createProduct)))
	mux.HandleFunc("POST /api/catalog/products/{id}/publish", guard.RequirePermission(features.PermCatalogModify, features.PublishProductEndpoint(m.publishProduct)))
	mux.HandleFunc("PUT /api/catalog/products/{id}", guard.RequirePermission(features.PermCatalogModify, features.UpdateProductDetailsEndpoint(m.updateProductDetails)))
	mux.HandleFunc("PUT /api/catalog/products/{id}/price", guard.RequirePermission(features.PermCatalogModify, features.UpdateProductPriceEndpoint(m.updateProductPrice)))
	mux.HandleFunc("POST /api/catalog/products/{id}/discontinue", guard.RequirePermission(features.PermCatalogModify, features.DiscontinueProductEndpoint(m.discontinueProduct)))
}
