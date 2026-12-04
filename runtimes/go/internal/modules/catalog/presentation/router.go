package presentation

import (
	"net/http"

	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/presentation"
	catapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/presentation/categories"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/presentation/products"
)

type Endpoints struct {
	svc   *catapp.Service
	guard *presentation.Guard
}

func NewEndpoints(svc *catapp.Service, guard *presentation.Guard) *Endpoints {
	return &Endpoints{svc: svc, guard: guard}
}

func (e *Endpoints) MapRoutes(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/catalog/categories", categories.GetCategoriesHandler(e.svc))
	mux.HandleFunc("POST /api/catalog/categories", e.guard.RequirePermission(PermCatalogModify, categories.CreateCategoryHandler(e.svc)))
	mux.HandleFunc("GET /api/catalog/products", products.SearchProductsHandler(e.svc))
	mux.HandleFunc("GET /api/catalog/products/{id}", products.GetProductByIDHandler(e.svc))
	mux.HandleFunc("POST /api/catalog/products", e.guard.RequirePermission(PermCatalogModify, products.CreateProductHandler(e.svc)))
	mux.HandleFunc("POST /api/catalog/products/{id}/publish", e.guard.RequirePermission(PermCatalogModify, products.PublishProductHandler(e.svc)))
	mux.HandleFunc("PUT /api/catalog/products/{id}", e.guard.RequirePermission(PermCatalogModify, products.UpdateProductDetailsHandler(e.svc)))
	mux.HandleFunc("PUT /api/catalog/products/{id}/price", e.guard.RequirePermission(PermCatalogModify, products.UpdateProductPriceHandler(e.svc)))
	mux.HandleFunc("POST /api/catalog/products/{id}/discontinue", e.guard.RequirePermission(PermCatalogModify, products.DiscontinueProductHandler(e.svc)))
}
