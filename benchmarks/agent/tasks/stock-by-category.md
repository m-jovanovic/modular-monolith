# Stock by category

Warehouse staff want to see and filter stock by product category.

- Every stock item returned by `GET /api/inventory/stock` and `GET /api/inventory/stock/{productId}` includes the
  product's catalog category: `categoryId` (UUID string) and `categoryName` (string).
- `GET /api/inventory/stock` accepts an optional `categoryId` query parameter. When it is present, only stock items
  of products in that category are returned. Paging, `totalCount` and the existing `lowStockOnly` filter keep working
  and combine with it. An unknown category returns an empty page. A `categoryId` that is not a UUID returns `400`
  with title `General.Validation` and exactly one error whose code is `CategoryId.InvalidFormat`.
- This works for every stock item, including the products created by the demo seed and products created and
  published later through the API.
