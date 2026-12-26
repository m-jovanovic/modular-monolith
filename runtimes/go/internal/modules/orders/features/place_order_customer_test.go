package features_test

import (
	"context"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/outbox"
	catcontracts "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/contracts"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/database"
	orddomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/features"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/tests/moduletest"
)

// profileArrives is a catalog that lets the customer's profile commit while the order is being placed.
type profileArrives struct {
	db       *database.DB
	customer *orddomain.Customer
}

func (c profileArrives) GetActiveProductsByIDs(ctx context.Context, ids []uuid.UUID) (map[uuid.UUID]catcontracts.ProductSnapshot, error) {
	if err := c.db.UpsertCustomer(ctx, c.customer, time.Now()); err != nil {
		return nil, err
	}
	return map[uuid.UUID]catcontracts.ProductSnapshot{
		ids[0]: {ProductID: ids[0], SKU: "SKU-1", Name: "Product", UnitPrice: domain.MustMoney("10.00"), Currency: "USD"},
	}, nil
}

func TestFirstOrderUsesTheProfileThatArrivedMeanwhile(t *testing.T) {
	ctx := context.Background()
	pool := moduletest.IsolatedDatabase(t, "orders")
	if err := orders.Migrate(ctx, pool); err != nil {
		t.Fatal(err)
	}
	db := database.NewDB(pool, outbox.NewSignal())
	customer := orddomain.CreateCustomer(uuid.New(), "ana@example.com", "Ana", "Lin", time.Now())
	handler := features.NewPlaceOrderHandler(db, profileArrives{db: db, customer: customer}, common.Clock(common.SystemClock))

	res, err := handler.Handle(ctx, features.PlaceOrderCommand{
		CustomerID: customer.ID, FallbackEmail: customer.Email, RecipientName: "Office",
		ShippingStreet: "1 Main", ShippingCity: "Oslo", ShippingCountry: "NO", ShippingPostalCode: "0150",
		Items: []features.PlaceOrderLineRequest{{ProductID: uuid.New(), Quantity: 1}},
	})
	if err != nil || res.IsFailure() {
		t.Fatalf("order not placed: %v %v", err, res.Error())
	}
	var name string
	if err := pool.QueryRow(ctx, "SELECT customer_name FROM orders.orders WHERE id = $1", res.Value()).Scan(&name); err != nil {
		t.Fatal(err)
	}
	if name != "Ana Lin" {
		t.Errorf("customer name = %q, want the profile name", name)
	}
}
