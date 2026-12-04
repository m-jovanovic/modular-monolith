using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Catalog.PublicApi;
using Orbit.Modules.Orders.Domain.Abstractions;
using Orbit.Modules.Orders.Domain.Customers;
using Orbit.Modules.Orders.Domain.Orders;

namespace Orbit.Modules.Orders.Application.Orders.PlaceOrder;

internal sealed class PlaceOrderCommandHandler(
    ICustomerRepository customerRepository,
    IOrderRepository orderRepository,
    ICatalogPublicApi catalogPublicApi,
    IDateTimeProvider dateTimeProvider,
    IOrdersUnitOfWork unitOfWork) : ICommandHandler<PlaceOrderCommand, Guid>
{
    public async Task<Result<Guid>> Handle(PlaceOrderCommand command, CancellationToken cancellationToken = default)
    {
        DateTime utcNow = dateTimeProvider.UtcNow;

        Customer? customer = await customerRepository.GetByIdAsync(command.CustomerId, cancellationToken);
        if (customer is null)
        {
            if (string.IsNullOrWhiteSpace(command.FallbackEmail))
            {
                return Result.Failure<Guid>(OrderErrors.CustomerNotFound(command.CustomerId));
            }

            string fallbackName = string.IsNullOrWhiteSpace(command.FallbackCustomerName)
                ? command.FallbackEmail.Split('@')[0]
                : command.FallbackCustomerName;

            customer = Customer.Create(
                command.CustomerId,
                command.FallbackEmail,
                fallbackName,
                string.Empty,
                utcNow);

            customerRepository.Insert(customer);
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
            recipientName: command.FallbackCustomerName);

        if (createResult is not Order order)
        {
            return createResult.Error;
        }

        orderRepository.Insert(order);
        await unitOfWork.SaveChangesAsync(cancellationToken);

        return order.Id;
    }
}
