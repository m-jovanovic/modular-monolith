# Customer returns

A customer can send back a delivered shipment.

- New endpoint `POST /api/shipments/{id}/return`, which requires the `shipments:manage` permission (anonymous `401`,
  missing permission `403`). Body: `{ "reason": "..." }`. The reason is trimmed and must be 1 to 500 characters;
  otherwise the response is `400` with title `General.Validation` and one error with code `Reason.NotEmpty` or
  `Reason.MaxLength`.
- Only a `Delivered` shipment can be returned. It becomes `Returned` and the call returns `204 No Content`. A
  shipment in any other status (including one already returned) returns `409` with title
  `Shipments.InvalidTransition`. An unknown shipment id returns `404`.
- `GET /api/shipments/{id}` then shows `"status": "Returned"`.
- The order the shipment belongs to moves to status `Returned`, visible on `GET /api/orders/{id}` and through the
  order list filter `GET /api/orders?status=Returned`.
- The returned units go back on the shelf: for each line of the shipment, the product's `quantityOnHand` grows by
  the line's quantity, and one stock movement is recorded with `movementType` `"Returned"` and a positive
  `quantityDelta` equal to that quantity.
- The order and stock updates may happen asynchronously, but each must happen exactly once, even when a message is
  delivered more than once or the process restarts.
