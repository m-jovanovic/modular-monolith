package getpurchaseorders

import "context"

type Reader interface {
	QueryPurchaseOrders(context.Context) ([]Response, error)
}

func Handle(ctx context.Context, store Reader) ([]Response, error) {
	return store.QueryPurchaseOrders(ctx)
}
