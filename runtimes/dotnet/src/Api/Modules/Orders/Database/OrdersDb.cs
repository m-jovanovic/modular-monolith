using ModularMonolith.Common.Database;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Outbox;
using ModularMonolith.Modules.Orders.Domain.Customers;
using ModularMonolith.Modules.Orders.Domain.Orders;

namespace ModularMonolith.Modules.Orders.Database;

/// <summary>
/// The orders module's write side: hand-written SQL against the <c>orders</c> schema on the request's
/// <see cref="DbSession"/>. An order is loaded with <c>FOR UPDATE</c> inside the use case's transaction, so a
/// cancellation and a saga event for the same order run one after the other.
/// </summary>
internal sealed class OrdersDb(DbSession session, ModuleOutbox<OrdersDbContext> outbox)
{
    public DbSession Session => session;

    public Task<Customer?> GetCustomerAsync(Guid customerId, CancellationToken cancellationToken) =>
        session.QuerySingleOrDefaultAsync<Customer>(
            """
            SELECT id, email, first_name, last_name, created_at_utc, profile_updated_at_utc
            FROM orders.customers
            WHERE id = @customerId
            """,
            new { customerId },
            cancellationToken);

    /// <summary>
    /// The customer, and the order they already placed with <paramref name="idempotencyKey"/> when the request
    /// carries one. Both in one statement: one round trip. Either can be missing without the other.
    /// </summary>
    public async Task<(Customer? Customer, Guid? ReplayedOrderId)> GetCustomerAndReplayedOrderAsync(
        Guid customerId,
        string? idempotencyKey,
        CancellationToken cancellationToken)
    {
        CustomerAndReplayedOrderRow row = await session.QuerySingleOrDefaultAsync<CustomerAndReplayedOrderRow>(
            """
            SELECT c.id AS Id, c.email AS Email, c.first_name AS FirstName, c.last_name AS LastName,
                   c.created_at_utc AS CreatedAtUtc, c.profile_updated_at_utc AS ProfileUpdatedAtUtc,
                   (SELECT o.id FROM orders.orders o
                    WHERE o.customer_id = @customerId AND o.idempotency_key = @idempotencyKey) AS ReplayedOrderId
            FROM (SELECT @customerId::uuid AS id) AS requested
            LEFT JOIN orders.customers c ON c.id = requested.id
            """,
            new { customerId, idempotencyKey },
            cancellationToken)
            ?? throw new InvalidOperationException("The customer lookup returned no row.");

        Customer? customer = row.Id is Guid id
            ? Customer.Create(id, row.Email!, row.FirstName!, row.LastName!, row.CreatedAtUtc!.Value, row.ProfileUpdatedAtUtc)
            : null;
        return (customer, row.ReplayedOrderId);
    }

    private sealed record CustomerAndReplayedOrderRow(
        Guid? Id,
        string? Email,
        string? FirstName,
        string? LastName,
        DateTime? CreatedAtUtc,
        DateTime? ProfileUpdatedAtUtc,
        Guid? ReplayedOrderId);

    /// <summary>
    /// Inserts the fallback customer of an order placement unless the customer already exists. Its
    /// <c>profile_updated_at_utc</c> stays null, so any Users event replaces it.
    /// </summary>
    public Task InsertCustomerIfMissingAsync(Customer customer, CancellationToken cancellationToken) =>
        session.ExecuteAsync(
            """
            INSERT INTO orders.customers (id, email, first_name, last_name, created_at_utc)
            VALUES (@Id, @Email, @FirstName, @LastName, @CreatedAtUtc)
            ON CONFLICT (id) DO NOTHING
            """,
            new { customer.Id, customer.Email, customer.FirstName, customer.LastName, customer.CreatedAtUtc },
            cancellationToken);

    /// <summary>
    /// Writes the profile a Users event carries. Events are handled in any order, so the row keeps the profile of
    /// the newest event: an older one changes nothing, and a fallback row (no timestamp) is always replaced.
    /// </summary>
    public Task UpsertCustomerProfileAsync(Customer customer, CancellationToken cancellationToken) =>
        session.ExecuteAsync(
            """
            INSERT INTO orders.customers AS c (id, email, first_name, last_name, created_at_utc, profile_updated_at_utc)
            VALUES (@Id, @Email, @FirstName, @LastName, @CreatedAtUtc, @ProfileUpdatedAtUtc)
            ON CONFLICT (id) DO UPDATE
            SET email = EXCLUDED.email, first_name = EXCLUDED.first_name, last_name = EXCLUDED.last_name,
                profile_updated_at_utc = EXCLUDED.profile_updated_at_utc
            WHERE c.profile_updated_at_utc IS NULL OR c.profile_updated_at_utc <= EXCLUDED.profile_updated_at_utc
            """,
            new { customer.Id, customer.Email, customer.FirstName, customer.LastName, customer.CreatedAtUtc, customer.ProfileUpdatedAtUtc },
            cancellationToken);

    public Task<Order?> GetForUpdateAsync(Guid orderId, CancellationToken cancellationToken, Guid? customerId = null) =>
        session.QuerySingleOrDefaultAsync<Order>(
            """
            SELECT id, order_number, customer_id, customer_name, customer_email, shipping_street, shipping_city,
                   shipping_country, shipping_postal_code, currency, total_amount, status, carrier, tracking_code,
                   rejection_reason, cancellation_reason, idempotency_key, fulfilment_started_at_utc,
                   created_at_utc, updated_at_utc
            FROM orders.orders
            WHERE id = @orderId AND (@customerId::uuid IS NULL OR customer_id = @customerId)
            FOR UPDATE
            """,
            new { orderId, customerId },
            cancellationToken);

    /// <summary>Takes the row locks of <see cref="GetForUpdateAsync"/> for several orders, always in the same order.</summary>
    public Task LockOrdersAsync(Guid[] orderIds, CancellationToken cancellationToken) =>
        session.ExecuteAsync(
            "SELECT id FROM orders.orders WHERE id = ANY(@orderIds) ORDER BY id FOR UPDATE",
            new { orderIds },
            cancellationToken);

    public async Task<Guid?> FindByIdempotencyKeyAsync(Guid customerId, string idempotencyKey, CancellationToken cancellationToken) =>
        await session.QuerySingleOrDefaultAsync<Guid?>(
            "SELECT id FROM orders.orders WHERE customer_id = @customerId AND idempotency_key = @idempotencyKey",
            new { customerId, idempotencyKey },
            cancellationToken);

    public async Task InsertAsync(Order order, CancellationToken cancellationToken)
    {
        // The order and its lines in one statement: one round trip whatever the size of the order. The foreign
        // key of the lines is checked when the statement ends, so both rows are there by then.
        OrderItem[] items = [.. order.Items];
        await session.WriteAsync(
            """
            WITH new_order AS (
                INSERT INTO orders.orders (
                    id, order_number, customer_id, customer_name, customer_email, shipping_street, shipping_city,
                    shipping_country, shipping_postal_code, currency, total_amount, status, idempotency_key,
                    created_at_utc, updated_at_utc)
                VALUES (
                    @Id, @OrderNumber, @CustomerId, @CustomerName, @CustomerEmail, @ShippingStreet, @ShippingCity,
                    @ShippingCountry, @ShippingPostalCode, @Currency, @TotalAmount, @Status, @IdempotencyKey,
                    @CreatedAtUtc, @UpdatedAtUtc)
            )
            INSERT INTO orders.order_items (id, order_id, product_id, sku, product_name, quantity, unit_price, line_total)
            SELECT unnest(@ItemIds), @Id, unnest(@ProductIds), unnest(@Skus),
                   unnest(@ProductNames), unnest(@Quantities), unnest(@UnitPrices), unnest(@LineTotals)
            """,
            new
            {
                order.Id,
                order.OrderNumber,
                order.CustomerId,
                order.CustomerName,
                order.CustomerEmail,
                order.ShippingStreet,
                order.ShippingCity,
                order.ShippingCountry,
                order.ShippingPostalCode,
                order.Currency,
                order.TotalAmount,
                Status = order.Status.ToString(),
                order.IdempotencyKey,
                order.CreatedAtUtc,
                order.UpdatedAtUtc,
                ItemIds = items.Select(i => i.Id).ToArray(),
                ProductIds = items.Select(i => i.ProductId).ToArray(),
                Skus = items.Select(i => i.Sku).ToArray(),
                ProductNames = items.Select(i => i.ProductName).ToArray(),
                Quantities = items.Select(i => i.Quantity).ToArray(),
                UnitPrices = items.Select(i => i.UnitPrice).ToArray(),
                LineTotals = items.Select(i => i.LineTotal).ToArray()
            },
            cancellationToken);

        await outbox.AddAsync(session, cancellationToken, order);
    }

    public async Task UpdateAsync(Order order, CancellationToken cancellationToken)
    {
        await session.WriteAsync(
            """
            UPDATE orders.orders
            SET status = @Status, carrier = @Carrier, tracking_code = @TrackingCode, rejection_reason = @RejectionReason,
                cancellation_reason = @CancellationReason, fulfilment_started_at_utc = @FulfilmentStartedAtUtc,
                updated_at_utc = @UpdatedAtUtc
            WHERE id = @Id
            """,
            new
            {
                order.Id,
                Status = order.Status.ToString(),
                order.Carrier,
                order.TrackingCode,
                order.RejectionReason,
                order.CancellationReason,
                order.FulfilmentStartedAtUtc,
                order.UpdatedAtUtc
            },
            cancellationToken);

        await outbox.AddAsync(session, cancellationToken, order);
    }

    /// <summary>
    /// Loads the order with a row lock, applies <paramref name="change"/>, and writes it back only when the change
    /// did something. Saga events for an unknown order, or that no longer apply, are acknowledged without a write.
    /// </summary>
    public Task<Result> ApplySagaChangeAsync(Guid orderId, Func<Order, bool> change, CancellationToken cancellationToken) =>
        session.InTransactionAsync(
            async () =>
            {
                Order? order = await GetForUpdateAsync(orderId, cancellationToken);
                if (order is null)
                {
                    return Result.Success();
                }

                // Two real transitions can share a timestamp. Let the aggregate report whether it changed.
                if (change(order))
                {
                    await UpdateAsync(order, cancellationToken);
                }

                return Result.Success();
            },
            cancellationToken);
}
