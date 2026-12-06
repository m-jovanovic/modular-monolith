using ModularMonolith.Common.Domain;
using ModularMonolith.Modules.Orders.Domain.Customers;
using ModularMonolith.Modules.Orders.Domain.Orders;
using ModularMonolith.Modules.Shipments.Domain.Shipments;
using Xunit;

namespace ModularMonolith.UnitTests.Domain;

public sealed class OrdersAndShipmentsDomainTests
{
    private static readonly DateTime Now = new(2026, 12, 3, 12, 0, 0, DateTimeKind.Utc);

    [Fact]
    public void Customer_And_Order_CoverAllStateGuardsAndErrors()
    {
        Customer customer = Customer.Create(Guid.NewGuid(), "Buyer@Example.COM", "Liam", "O'Connor", Now);
        Assert.Equal("buyer@example.com", customer.Email);
        Assert.Equal("Liam O'Connor", customer.FullName);

        customer.UpdateName(" William ", " Connor ");
        Assert.Equal("William Connor", customer.FullName);

        // Empty lines rejected
        Result<Order> empty = Order.Create(
            customer.Id, customer.FullName, customer.Email,
            "1 St", "Austin", "USA", "78701", "USD", [], Now);
        Assert.True(empty.IsFailure);
        Assert.Equal(OrderErrors.EmptyOrder, empty.Error);

        Order order = Order.Create(
            customer.Id, customer.FullName, customer.Email,
            "1 St", "Austin", "USA", "78701", "usd",
            [new OrderLineSnapshot(Guid.NewGuid(), "SKU-1", "Switch", 2, 100m)],
            Now, recipientName: "  Receiving Desk  ").ValueOrThrow;

        OrderPlacedDomainEvent placed = Assert.IsType<OrderPlacedDomainEvent>(Assert.Single(order.DomainEvents));
        Assert.Equal(customer.Id, placed.CustomerId);
        Assert.Equal(customer.FullName, placed.CustomerName);
        Assert.Equal("Receiving Desk", placed.RecipientName);

        Assert.Single(order.Items);
        Assert.Equal("USD", order.Currency);

        // MarkDelivered is no-op while PendingStock
        order.MarkDelivered(Now.AddMinutes(1));
        Assert.Equal(OrderStatus.PendingStock, order.Status);

        // ConfirmStock transitions once; second call and RejectNoStock are no-ops
        order.ConfirmStock(Now.AddMinutes(2));
        Assert.Equal(OrderStatus.Confirmed, order.Status);
        order.ConfirmStock(Now.AddMinutes(3));
        order.RejectNoStock("Too late", Now.AddMinutes(4));
        Assert.Equal(OrderStatus.Confirmed, order.Status);

        // Cancel with blank reason sets default reason
        Assert.True(order.Cancel("   ", Now.AddMinutes(5)).IsSuccess);
        Assert.Equal(OrderStatus.Cancelled, order.Status);
        Assert.Equal("Customer requested cancellation", order.CancellationReason);

        // MarkShipped is no-op on Cancelled
        order.MarkShipped("DHL", "TRK-1", Now.AddMinutes(6));
        Assert.Equal(OrderStatus.Cancelled, order.Status);

        // Error factories
        Guid oid = Guid.NewGuid();
        Assert.Equal(ErrorType.NotFound, OrderErrors.NotFound(oid).Type);
        Assert.Equal(ErrorType.NotFound, OrderErrors.CustomerNotFound(oid).Type);
        Assert.Equal(ErrorType.Problem, OrderErrors.ProductUnavailable(oid).Type);
        Assert.Equal(ErrorType.Problem, OrderErrors.MixedCurrenciesNotSupported.Type);
        Assert.Equal(ErrorType.Conflict, OrderErrors.CannotCancelInStatus(OrderStatus.Delivered).Type);
    }

    [Fact]
    public void Shipment_CoverAllTransitionGuardsDefaultsAndErrors()
    {
        Shipment shipment = Shipment.Create(
            Guid.NewGuid(),
            "ORB-20261203-AAAAAAAA",
            "Jane Doe",
            "100 Main St",
            "Seattle",
            "USA",
            "98101",
            [new ShipmentItemInput(Guid.NewGuid(), "SKU-1", "Blade", 1)],
            Now);

        Assert.Single(shipment.Items);
        Assert.Equal(ShipmentStatus.Pending, shipment.Status);

        // ConfirmDelivery while Pending fails
        Assert.True(shipment.ConfirmDelivery(Now).IsFailure);

        // StartPicking succeeds once, second call fails
        Assert.True(shipment.StartPicking(Now.AddMinutes(1)).IsSuccess);
        Assert.True(shipment.StartPicking(Now.AddMinutes(2)).IsFailure);

        // MarkPacked succeeds once, second call fails
        Assert.True(shipment.MarkPacked(Now.AddMinutes(3)).IsSuccess);
        Assert.True(shipment.MarkPacked(Now.AddMinutes(4)).IsFailure);

        // Dispatch with empty carrier & null trackingCode fills defaults
        Assert.True(shipment.Dispatch("  ", null, Now.AddMinutes(5)).IsSuccess);
        Assert.Equal("DHL Express", shipment.Carrier);
        Assert.StartsWith("TRK-", shipment.TrackingCode, StringComparison.Ordinal);

        // Dispatch again fails
        Assert.True(shipment.Dispatch("UPS", "123", Now.AddMinutes(6)).IsFailure);

        // ConfirmDelivery succeeds
        Assert.True(shipment.ConfirmDelivery(Now.AddMinutes(7)).IsSuccess);
        Assert.Equal(ShipmentStatus.Delivered, shipment.Status);

        // Cancel idempotency on Pending -> Cancelled -> Cancelled
        Shipment cancellable = Shipment.Create(
            Guid.NewGuid(), "ORB-2", "Bob", "2 St", "NYC", "USA", "10001", [], Now);
        Assert.True(cancellable.CancelBeforeDispatch(Now).IsSuccess);
        Assert.True(cancellable.CancelBeforeDispatch(Now).IsSuccess);
        Assert.Equal(ShipmentStatus.Cancelled, cancellable.Status);

        Assert.Equal(ErrorType.NotFound, ShipmentErrors.NotFound(Guid.NewGuid()).Type);
        Assert.Equal(ErrorType.Conflict, ShipmentErrors.InvalidTransition(ShipmentStatus.Delivered, "cancel").Type);
    }
}
