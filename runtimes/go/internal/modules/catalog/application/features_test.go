package application_test

import (
	"context"
	"errors"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	catapp "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/application"
	catdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/domain"
)

type fixedClock struct{ t time.Time }

func (c fixedClock) NowUTC() time.Time { return c.t }

type noopBus struct{}

func (noopBus) Publish(context.Context, application.IntegrationEvent) error { return nil }

type fakeCatalogStore struct {
	catExistsErr, getCatErr, insCatErr, qCatsErr error
	skuExistsErr, getProdErr, insProdErr, saveProdErr, qProdErr, srchErr error

	catExists bool
	cat       *catdomain.Category
	cats      []catapp.CategoryResponse
	skuExists bool
	prod      *catdomain.Product
	prodResp  *catapp.ProductResponse
}

func (s *fakeCatalogStore) CategoryExistsBySlug(context.Context, string) (bool, error) {
	return s.catExists, s.catExistsErr
}
func (s *fakeCatalogStore) GetCategoryByID(context.Context, uuid.UUID) (*catdomain.Category, error) {
	return s.cat, s.getCatErr
}
func (s *fakeCatalogStore) InsertCategory(context.Context, *catdomain.Category) error { return s.insCatErr }
func (s *fakeCatalogStore) QueryCategories(context.Context) ([]catapp.CategoryResponse, error) {
	return s.cats, s.qCatsErr
}
func (s *fakeCatalogStore) ProductExistsBySKU(context.Context, string) (bool, error) {
	return s.skuExists, s.skuExistsErr
}
func (s *fakeCatalogStore) GetProductByID(context.Context, uuid.UUID) (*catdomain.Product, error) {
	return s.prod, s.getProdErr
}
func (s *fakeCatalogStore) InsertProduct(context.Context, *catdomain.Product) error { return s.insProdErr }
func (s *fakeCatalogStore) SaveProduct(context.Context, *catdomain.Product) error   { return s.saveProdErr }
func (s *fakeCatalogStore) QueryProductByID(context.Context, uuid.UUID) (*catapp.ProductResponse, error) {
	return s.prodResp, s.qProdErr
}
func (s *fakeCatalogStore) SearchProducts(context.Context, string, *uuid.UUID, string, int, int) (application.PagedList[catapp.ProductResponse], error) {
	return application.PagedList[catapp.ProductResponse]{}, s.srchErr
}

func TestCatalogServiceValidationAndErrorBranches(t *testing.T) {
	ctx := context.Background()
	now := time.Now().UTC()
	boom := errors.New("db err")
	st := &fakeCatalogStore{}
	svc := catapp.NewService(st, fixedClock{now}, noopBus{})

	// CreateCategory: description too long, exists err, insert err
	if r, _ := svc.CreateCategory(ctx, catapp.CreateCategoryCommand{Slug: "ok", Name: "Ok", Description: strings.Repeat("x", 501)}); r.IsSuccess() {
		t.Fatal("expected description length validation failure")
	}
	st.catExistsErr = boom
	if _, err := svc.CreateCategory(ctx, catapp.CreateCategoryCommand{Slug: "ok", Name: "Ok"}); !errors.Is(err, boom) {
		t.Fatal("expected catExistsErr")
	}
	st.catExistsErr = nil
	st.insCatErr = boom
	if _, err := svc.CreateCategory(ctx, catapp.CreateCategoryCommand{Slug: "ok", Name: "Ok"}); !errors.Is(err, boom) {
		t.Fatal("expected insCatErr")
	}
	st.insCatErr = nil

	// GetCategories: err + nil slice normalization
	st.qCatsErr = boom
	if _, err := svc.GetCategories(ctx); !errors.Is(err, boom) {
		t.Fatal("expected qCatsErr")
	}
	st.qCatsErr = nil
	if r, err := svc.GetCategories(ctx); err != nil || r.Value() == nil {
		t.Fatal("expected non-nil empty categories slice")
	}

	// CreateProduct: all validation fields + store errors
	if r, _ := svc.CreateProduct(ctx, catapp.CreateProductCommand{
		CategoryID: uuid.Nil, SKU: "bad sku", Name: "", Description: strings.Repeat("d", 2001),
		UnitPrice: 0, Currency: "US", WeightGrams: 0, InitialStockQuantity: -1, ReorderThreshold: -1,
	}); r.IsSuccess() {
		t.Fatal("expected CreateProduct validation failure")
	}
	validProd := catapp.CreateProductCommand{
		CategoryID: uuid.New(), SKU: "SKU-1", Name: "Prod", UnitPrice: 10, Currency: "USD", WeightGrams: 100,
	}
	st.getCatErr = boom
	if _, err := svc.CreateProduct(ctx, validProd); !errors.Is(err, boom) {
		t.Fatal("expected getCatErr")
	}
	st.getCatErr = nil
	st.cat = &catdomain.Category{ID: validProd.CategoryID}
	st.skuExistsErr = boom
	if _, err := svc.CreateProduct(ctx, validProd); !errors.Is(err, boom) {
		t.Fatal("expected skuExistsErr")
	}
	st.skuExistsErr = nil
	st.insProdErr = boom
	if _, err := svc.CreateProduct(ctx, validProd); !errors.Is(err, boom) {
		t.Fatal("expected insProdErr")
	}
	st.insProdErr = nil

	// PublishProduct: nil ID, GetProductByID err, not found, SaveProduct err
	if r, _ := svc.PublishProduct(ctx, uuid.Nil); r.IsSuccess() {
		t.Fatal("expected nil product ID validation failure")
	}
	st.getProdErr = boom
	if _, err := svc.PublishProduct(ctx, uuid.New()); !errors.Is(err, boom) {
		t.Fatal("expected getProdErr")
	}
	st.getProdErr = nil
	if r, _ := svc.PublishProduct(ctx, uuid.New()); r.IsSuccess() {
		t.Fatal("expected not found")
	}
	st.prod = catdomain.CreateDraftProduct(validProd.CategoryID, "SKU-1", "P", "", 10, "USD", 10, 1, 1, now).Value()
	st.saveProdErr = boom
	if _, err := svc.PublishProduct(ctx, st.prod.ID); !errors.Is(err, boom) {
		t.Fatal("expected saveProdErr on publish")
	}
	st.saveProdErr = nil

	// UpdateProductDetails: validation, getProdErr, not found, discontinued failure, saveProdErr
	if r, _ := svc.UpdateProductDetails(ctx, catapp.UpdateProductDetailsCommand{
		ProductID: uuid.Nil, Name: "", Description: strings.Repeat("d", 2001), WeightGrams: 0,
	}); r.IsSuccess() {
		t.Fatal("expected UpdateProductDetails validation failure")
	}
	st.getProdErr = boom
	if _, err := svc.UpdateProductDetails(ctx, catapp.UpdateProductDetailsCommand{ProductID: uuid.New(), Name: "N", WeightGrams: 5}); !errors.Is(err, boom) {
		t.Fatal("expected getProdErr")
	}
	st.getProdErr = nil
	st.prod = nil
	if r, _ := svc.UpdateProductDetails(ctx, catapp.UpdateProductDetailsCommand{ProductID: uuid.New(), Name: "N", WeightGrams: 5}); r.IsSuccess() {
		t.Fatal("expected not found")
	}
	discProd := catdomain.CreateDraftProduct(validProd.CategoryID, "SKU-D", "P", "", 10, "USD", 10, 1, 1, now).Value()
	discProd.Discontinue(now)
	st.prod = discProd
	if r, _ := svc.UpdateProductDetails(ctx, catapp.UpdateProductDetailsCommand{ProductID: discProd.ID, Name: "N", WeightGrams: 5}); r.IsSuccess() {
		t.Fatal("expected discontinued update failure")
	}
	st.prod = catdomain.CreateDraftProduct(validProd.CategoryID, "SKU-2", "P", "", 10, "USD", 10, 1, 1, now).Value()
	st.saveProdErr = boom
	if _, err := svc.UpdateProductDetails(ctx, catapp.UpdateProductDetailsCommand{ProductID: st.prod.ID, Name: "N", WeightGrams: 5}); !errors.Is(err, boom) {
		t.Fatal("expected saveProdErr")
	}
	st.saveProdErr = nil

	// UpdateProductPrice: validation, getProdErr, not found, discontinued, saveProdErr
	if r, _ := svc.UpdateProductPrice(ctx, uuid.Nil, 0); r.IsSuccess() {
		t.Fatal("expected validation failure")
	}
	st.getProdErr = boom
	if _, err := svc.UpdateProductPrice(ctx, uuid.New(), 20); !errors.Is(err, boom) {
		t.Fatal("expected getProdErr")
	}
	st.getProdErr = nil
	st.prod = nil
	if r, _ := svc.UpdateProductPrice(ctx, uuid.New(), 20); r.IsSuccess() {
		t.Fatal("expected not found")
	}
	st.prod = discProd
	if r, _ := svc.UpdateProductPrice(ctx, discProd.ID, 20); r.IsSuccess() {
		t.Fatal("expected discontinued failure")
	}
	st.prod = catdomain.CreateDraftProduct(validProd.CategoryID, "SKU-3", "P", "", 10, "USD", 10, 1, 1, now).Value()
	st.saveProdErr = boom
	if _, err := svc.UpdateProductPrice(ctx, st.prod.ID, 25); !errors.Is(err, boom) {
		t.Fatal("expected saveProdErr")
	}
	st.saveProdErr = nil

	// DiscontinueProduct: nil ID, getProdErr, not found, already discontinued, saveProdErr
	if r, _ := svc.DiscontinueProduct(ctx, uuid.Nil); r.IsSuccess() {
		t.Fatal("expected validation failure")
	}
	st.getProdErr = boom
	if _, err := svc.DiscontinueProduct(ctx, uuid.New()); !errors.Is(err, boom) {
		t.Fatal("expected getProdErr")
	}
	st.getProdErr = nil
	st.prod = nil
	if r, _ := svc.DiscontinueProduct(ctx, uuid.New()); r.IsSuccess() {
		t.Fatal("expected not found")
	}
	st.prod = discProd
	if r, _ := svc.DiscontinueProduct(ctx, discProd.ID); r.IsSuccess() {
		t.Fatal("expected already discontinued failure")
	}
	st.prod = catdomain.CreateDraftProduct(validProd.CategoryID, "SKU-4", "P", "", 10, "USD", 10, 1, 1, now).Value()
	st.saveProdErr = boom
	if _, err := svc.DiscontinueProduct(ctx, st.prod.ID); !errors.Is(err, boom) {
		t.Fatal("expected saveProdErr")
	}
	st.saveProdErr = nil

	// GetProductByID error & SearchProducts clamping + error
	st.qProdErr = boom
	if _, err := svc.GetProductByID(ctx, uuid.New()); !errors.Is(err, boom) {
		t.Fatal("expected qProdErr")
	}
	st.srchErr = boom
	if _, err := svc.SearchProducts(ctx, "", nil, "", 0, 0); !errors.Is(err, boom) {
		t.Fatal("expected srchErr")
	}
	st.srchErr = nil
	if r, err := svc.SearchProducts(ctx, "", nil, "", 1, 500); err != nil || r.IsFailure() {
		t.Fatal("expected SearchProducts pageSize > 100 to succeed")
	}
}
