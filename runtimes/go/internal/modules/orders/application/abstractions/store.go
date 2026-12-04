package abstractions

import (
	"context"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/application"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application/orders/getorderbyid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/application/orders/getordersoverview"
	orddomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/orders/domain"
)

type (
	OrderItemResponse      = getorderbyid.OrderItemResponse
	OrderResponse          = getorderbyid.OrderResponse
	OrdersOverviewResponse = getordersoverview.OrdersOverviewResponse
)

type Store interface {
	GetCustomerByID(ctx context.Context, id uuid.UUID) (*orddomain.Customer, error)
	UpsertCustomer(ctx context.Context, c *orddomain.Customer) error

	GetOrderByID(ctx context.Context, id uuid.UUID) (*orddomain.Order, error)
	InsertOrderWithOptionalCustomer(ctx context.Context, newCustomer *orddomain.Customer, order *orddomain.Order) error
	SaveOrder(ctx context.Context, order *orddomain.Order) error

	QueryOrderByID(ctx context.Context, id uuid.UUID) (*OrderResponse, error)
	QueryOrders(ctx context.Context, customerID *uuid.UUID, status string, page, pageSize int) (application.PagedList[OrderResponse], error)
	QueryOrdersOverview(ctx context.Context, customerID *uuid.UUID) (OrdersOverviewResponse, error)
}
