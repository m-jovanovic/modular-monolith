using System.Security.Claims;
using FluentValidation;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Microsoft.EntityFrameworkCore;
using ModularMonolith.Common.Auth;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Common.Outbox;
using ModularMonolith.Common.Web;
using ModularMonolith.Modules.Catalog.Contracts;
using ModularMonolith.Modules.Orders.Contracts;
using ModularMonolith.Modules.Orders.Database;
using ModularMonolith.Modules.Orders.Domain.Customers;
using ModularMonolith.Modules.Orders.Domain.Orders;

namespace ModularMonolith.Modules.Orders.Features.Orders;

public sealed record PlaceOrderCommand(
    Guid CustomerId,
    string? FallbackEmail,
    string? FallbackCustomerName,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    IReadOnlyCollection<PlaceOrderLineRequest> Items,
    string? IdempotencyKey = null);

public sealed record PlaceOrderLineRequest(Guid ProductId, int Quantity);

internal sealed class PlaceOrderCommandHandler(
    ICatalogPublicApi catalogPublicApi,
    TimeProvider timeProvider,
    IValidator<PlaceOrderCommand> validator,
    OrdersDbContext dbContext)
{
    public async Task<Result<Guid>> Handle(PlaceOrderCommand command, CancellationToken cancellationToken = default)
    {
        if (await validator.ValidateToErrorAsync(command, cancellationToken) is Error validationError)
        {
            return validationError;
        }

        string? idempotencyKey = string.IsNullOrWhiteSpace(command.IdempotencyKey) ? null : command.IdempotencyKey.Trim();
        if (idempotencyKey is not null && await FindByIdempotencyKeyAsync(command.CustomerId, idempotencyKey, cancellationToken) is Guid replayedOrderId)
        {
            return replayedOrderId;
        }

        DateTime utcNow = timeProvider.GetUtcNow().UtcDateTime;

        Customer? customer = await dbContext.Customers.SingleOrDefaultAsync(c => c.Id == command.CustomerId, cancellationToken);
        if (customer is null)
        {
            if (string.IsNullOrWhiteSpace(command.FallbackEmail))
            {
                return Result.Failure<Guid>(OrderErrors.CustomerNotFound(command.CustomerId));
            }

            string fallbackName = string.IsNullOrWhiteSpace(command.FallbackCustomerName)
                ? command.FallbackEmail.Split('@')[0]
                : command.FallbackCustomerName;

            Customer fallback = Customer.Create(
                command.CustomerId,
                command.FallbackEmail,
                fallbackName,
                string.Empty,
                utcNow);

            // The user-registered event may create the same customer at the same moment, so insert idempotently
            // instead of tracking a new entity that would fail on the primary key.
            await dbContext.Database.ExecuteSqlAsync(
                $"""
                INSERT INTO orders.customers (id, email, first_name, last_name, created_at_utc)
                VALUES ({fallback.Id}, {fallback.Email}, {fallback.FirstName}, {fallback.LastName}, {fallback.CreatedAtUtc})
                ON CONFLICT (id) DO NOTHING
                """,
                cancellationToken);

            customer = await dbContext.Customers.SingleAsync(c => c.Id == command.CustomerId, cancellationToken);
        }

        // Consolidate duplicate product lines if present
        PlaceOrderLineRequest[] consolidatedLines = command.Items
            .GroupBy(i => i.ProductId)
            .Select(g => new PlaceOrderLineRequest(g.Key, g.Sum(x => x.Quantity)))
            .ToArray();

        Guid[] productIds = consolidatedLines.Select(l => l.ProductId).ToArray();
        IReadOnlyDictionary<Guid, ProductSnapshot> products =
            await catalogPublicApi.GetActiveProductsByIdsAsync(productIds, cancellationToken);

        List<OrderLineSnapshot> snapshots = [];
        string? orderCurrency = null;

        foreach (PlaceOrderLineRequest requested in consolidatedLines)
        {
            if (!products.TryGetValue(requested.ProductId, out ProductSnapshot? product))
            {
                return Result.Failure<Guid>(OrderErrors.ProductUnavailable(requested.ProductId));
            }

            orderCurrency ??= product.Currency;
            if (!string.Equals(orderCurrency, product.Currency, StringComparison.OrdinalIgnoreCase))
            {
                return Result.Failure<Guid>(OrderErrors.MixedCurrenciesNotSupported);
            }

            snapshots.Add(new OrderLineSnapshot(
                product.ProductId,
                product.Sku,
                product.Name,
                requested.Quantity,
                product.UnitPrice));
        }

        Result<Order> createResult = Order.Create(
            customer.Id,
            customer.FullName,
            customer.Email,
            command.ShippingStreet,
            command.ShippingCity,
            command.ShippingCountry,
            command.ShippingPostalCode,
            orderCurrency ?? "USD",
            snapshots,
            utcNow,
            recipientName: command.FallbackCustomerName,
            idempotencyKey: idempotencyKey);

        if (createResult is not Order order)
        {
            return createResult.Error;
        }

        dbContext.Orders.Add(order);
        try
        {
            await dbContext.SaveChangesAsync(cancellationToken);
        }
        catch (DbUpdateException) when (idempotencyKey is not null)
        {
            // A concurrent retry with the same key placed the order first; anything else is a real failure.
            dbContext.ChangeTracker.Clear();
            return await FindByIdempotencyKeyAsync(command.CustomerId, idempotencyKey, cancellationToken)
                ?? throw new InvalidOperationException("Placing the order failed and no order exists for its idempotency key.");
        }

        return order.Id;
    }

    private Task<Guid?> FindByIdempotencyKeyAsync(Guid customerId, string idempotencyKey, CancellationToken cancellationToken) =>
        dbContext.Orders
            .AsNoTracking()
            .Where(o => o.CustomerId == customerId && o.IdempotencyKey == idempotencyKey)
            .Select(o => (Guid?)o.Id)
            .SingleOrDefaultAsync(cancellationToken);
}

internal sealed class PlaceOrderCommandValidator : AbstractValidator<PlaceOrderCommand>
{
    public PlaceOrderCommandValidator()
    {
        RuleFor(c => c.CustomerId).NotEmpty();
        RuleFor(c => c.FallbackCustomerName).Must(name => name is null || name.Trim().EnumerateRunes().Count() <= 200)
            .WithErrorCode(ValidationRules.MaxLength)
            .WithMessage("Recipient name must be at most 200 characters.")
            .OverridePropertyName("RecipientName");
        RuleFor(c => c.ShippingStreet).NotEmpty().MaximumLength(250);
        RuleFor(c => c.ShippingCity).NotEmpty().MaximumLength(100);
        RuleFor(c => c.ShippingCountry).NotEmpty().MaximumLength(100);
        RuleFor(c => c.ShippingPostalCode).NotEmpty().MaximumLength(30);
        RuleFor(c => c.Items).NotEmpty();
        RuleFor(c => c.IdempotencyKey).MaximumLength(100).OverridePropertyName("IdempotencyKey");
        RuleForEach(c => c.Items).ChildRules(line =>
        {
            line.RuleFor(x => x.ProductId).NotEmpty();
            line.RuleFor(x => x.Quantity).GreaterThan(0).LessThanOrEqualTo(10_000);
        });
    }
}

internal static class PlaceOrderEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/orders", async (
            ClaimsPrincipal claims,
            Request request,
            [Microsoft.AspNetCore.Mvc.FromHeader(Name = "Idempotency-Key")] string? idempotencyKey,
            PlaceOrderCommandHandler handler,
            CancellationToken cancellationToken) =>
        {
            string? sub = claims.FindFirstValue(CustomClaims.InternalUserId)
                ?? claims.FindFirstValue("sub")
                ?? claims.FindFirstValue(ClaimTypes.NameIdentifier);
            if (!Guid.TryParse(sub, out Guid customerId))
            {
                return Results.Unauthorized();
            }

            string? email = claims.FindFirstValue("email") ?? claims.FindFirstValue(ClaimTypes.Email);

            PlaceOrderLineRequest[] lines = request.Items
                .Select(i => new PlaceOrderLineRequest(i.ProductId, i.Quantity))
                .ToArray();

            Result<Guid> result = await handler.Handle(
                new PlaceOrderCommand(
                    customerId,
                    email,
                    request.RecipientName,
                    request.ShippingStreet,
                    request.ShippingCity,
                    request.ShippingCountry,
                    request.ShippingPostalCode,
                    lines,
                    idempotencyKey),
                cancellationToken);

            return result.Match(
                orderId => Results.Created($"/api/orders/{orderId}", new { orderId }),
                ApiResults.Problem);
        })
        .RequirePermission(Permissions.CreateOrders)
        .WithTags(Tags.Orders);
    }

    internal sealed record OrderLineItemInput(Guid ProductId, int Quantity);

    internal sealed record Request(
        string? RecipientName,
        string ShippingStreet,
        string ShippingCity,
        string ShippingCountry,
        string ShippingPostalCode,
        IReadOnlyCollection<OrderLineItemInput> Items);
}

internal sealed class OrderPlacedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<OrderPlacedDomainEvent>
{
    public override async Task Handle(
        OrderPlacedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        OrderLineItemContract[] items = domainEvent.Items
            .Select(i => new OrderLineItemContract(i.ProductId, i.Sku, i.ProductName, i.Quantity, i.UnitPrice))
            .ToArray();

        await eventBus.PublishAsync(
            new OrderPlacedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.OrderId,
                domainEvent.OrderNumber,
                domainEvent.CustomerId,
                domainEvent.CustomerName,
                domainEvent.CustomerEmail,
                domainEvent.ShippingStreet,
                domainEvent.ShippingCity,
                domainEvent.ShippingCountry,
                domainEvent.ShippingPostalCode,
                items,
                domainEvent.RecipientName),
            cancellationToken);
    }
}
