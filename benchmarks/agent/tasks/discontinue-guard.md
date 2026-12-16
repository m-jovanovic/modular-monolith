# Don't discontinue products with open supplier orders

Discontinuing a product while a supplier purchase order is still outstanding leaves the warehouse with incoming
stock it can no longer sell.

- `POST /api/catalog/products/{id}/discontinue` returns `409 Conflict` with title `Catalog.OpenPurchaseOrders` when
  the product has at least one supplier purchase order in status `Open` or `PartiallyReceived`. The product stays
  `Active` and nothing else changes.
- Once every purchase order of the product is fully received or cancelled, discontinuing works exactly as before
  (`204 No Content`).
- The check must see a purchase order as soon as `POST /api/inventory/purchase-orders` has returned `201`: there is
  no window in which a product with an open purchase order can still be discontinued.
- All other behaviour of the discontinue endpoint (`404` for an unknown product, `400` when it is already
  discontinued, discontinuing a draft product) is unchanged.
