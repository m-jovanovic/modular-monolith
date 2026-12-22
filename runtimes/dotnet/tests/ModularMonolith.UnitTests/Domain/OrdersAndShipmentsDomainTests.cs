using ModularMonolith.Common.Domain;
using ModularMonolith.Modules.Orders.Domain.Customers;
using ModularMonolith.Modules.Orders.Domain.Orders;
using ModularMonolith.Modules.Orders.Features.Orders;
using ModularMonolith.Modules.Shipments.Domain.Shipments;
using Xunit;

namespace ModularMonolith.UnitTests.Domain;

public sealed class OrdersAndShipmentsDomainTests
{
    private static readonly DateTime Now = new(2026, 12, 3, 12, 0, 0, DateTimeKind.Utc);

    [Fact]
    public void OversizedOrders_ReportTheLineLimitWithoutPerLineErrors()
    {
        const int limit = PlaceOrderCommandValidator.MaxLines;
        PlaceOrderLineRequest[] lines = [.. Enumerable.Repeat(new PlaceOrderLineRequest(Guid.NewGuid(), 1), limit + 1)];
        lines[limit - 1] = new PlaceOrderLineRequest(Guid.Empty, 0);
        PlaceOrderCommand command = new(Guid.NewGuid(), null, null, "Street", "City", "Country", "123", lines);
        PlaceOrderCommandValidator validator = new();

        var failure = Assert.Single(validator.Validate(command).Errors);
        Assert.Equal(nameof(command.Items), failure.PropertyName);
        Assert.Equal("MaxLength", failure.ErrorCode);

        var atLimit = validator.Validate(command with { Items = lines[..limit] });
        Assert.Contains(atLimit.Errors, e => e.PropertyName == $"Items[{limit - 1}].Quantity");
    }

    [Fact]
    public void FallbackCustomerName_IsCutToTheColumnWidthInWholeCharacters()
    {
        const int max = PlaceOrderCommandHandler.FallbackCustomerNameMaxLength;

        Assert.Equal("Short name", PlaceOrderCommandHandler.TruncateToCharacters("Short name", max));
        Assert.Equal(new string('a', max), PlaceOrderCommandHandler.TruncateToCharacters(new string('a', max + 50), max));

        string emoji = string.Concat(Enumerable.Repeat("\U0001F600", max + 1));
        string cut = PlaceOrderCommandHandler.TruncateToCharacters(emoji, max);
        Assert.Equal(max, cut.EnumerateRunes().Count());
        Assert.Equal(max * 2, cut.Length);
    }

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

        // ConfirmStock transitions once; second call and RejectNoStock are no-ops
        order.ConfirmStock(Now.AddMinutes(2));
        Assert.Equal(OrderStatus.Confirmed, order.Status);
        order.ConfirmStock(Now.AddMinutes(3));
        order.RejectNoStock("Too late", Now.AddMinutes(4));
        Assert.Equal(OrderStatus.Confirmed, order.Status);

        // Cancel with blank reason sets default reason; the order waits for Shipments to accept it
        Assert.True(order.Cancel("   ", Now.AddMinutes(5)).IsSuccess);
        Assert.Equal(OrderStatus.CancellationPending, order.Status);
        Assert.Equal("Customer requested cancellation", order.CancellationReason);
        Assert.True(order.Cancel("Again", Now.AddMinutes(5)).IsSuccess);
        Assert.Single(order.DomainEvents.OfType<OrderCancelledDomainEvent>());
        order.ConfirmCancellation(Now.AddMinutes(5));
        Assert.Equal(OrderStatus.Cancelled, order.Status);
        Assert.Equal(OrderErrors.CannotCancelInStatus(OrderStatus.Cancelled), order.Cancel("Again", Now.AddMinutes(5)).Error);

        // MarkShipped and MarkDelivered are no-ops on Cancelled
        order.MarkShipped("DHL", "TRK-1", Now.AddMinutes(6));
        order.MarkDelivered(Now.AddMinutes(7));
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
    public void Order_DeliveredBeforeDispatched_EndsDeliveredWithCarrierAndTrackingCode()
    {
        Order order = NewOrder();
        order.ConfirmStock(Now.AddMinutes(1));

        order.MarkDelivered(Now.AddMinutes(2));
        Assert.Equal(OrderStatus.Delivered, order.Status);
        Assert.Null(order.Carrier);

        order.MarkShipped("DHL", "TRK-1", Now.AddMinutes(3));

        Assert.Equal(OrderStatus.Delivered, order.Status);
        Assert.Equal("DHL", order.Carrier);
        Assert.Equal("TRK-1", order.TrackingCode);
        // The late dispatch updates tracking details without reversing delivery.
        Assert.Equal(Now.AddMinutes(3), order.UpdatedAtUtc);
        Assert.Empty(order.DomainEvents);
    }

    [Fact]
    public void Order_DeliveredWhilePendingStock_ThenDispatched_ThenStockConfirmed_EndsDeliveredWithCarrierAndTrackingCode()
    {
        Order order = NewOrder();

        order.MarkDelivered(Now.AddMinutes(1));
        Assert.Equal(OrderStatus.Delivered, order.Status);
        Assert.Equal(Now.AddMinutes(1), order.UpdatedAtUtc);

        order.MarkShipped("UPS", "TRK-2", Now.AddMinutes(2));
        order.ConfirmStock(Now.AddMinutes(3));
        order.RejectNoStock("Too late", Now.AddMinutes(4));

        Assert.Equal(OrderStatus.Delivered, order.Status);
        Assert.Equal("UPS", order.Carrier);
        Assert.Equal("TRK-2", order.TrackingCode);
        Assert.Null(order.RejectionReason);
        Assert.Equal(Now.AddMinutes(2), order.UpdatedAtUtc);
        Assert.Empty(order.DomainEvents);
    }

    [Fact]
    public void Order_DispatchRedeliveredAfterDelivered_KeepsTheFirstCarrierAndTrackingCode()
    {
        Order order = NewOrder();
        order.ConfirmStock(Now.AddMinutes(1));

        order.MarkShipped("DHL", "TRK-1", Now.AddMinutes(2));
        Assert.Equal(OrderStatus.Shipped, order.Status);
        Assert.False(order.MarkShipped("UPS", "TRK-OTHER", Now.AddMinutes(3)));
        Assert.Equal("DHL", order.Carrier);
        Assert.Equal("TRK-1", order.TrackingCode);
        Assert.Equal(Now.AddMinutes(2), order.UpdatedAtUtc);
        order.MarkDelivered(Now.AddMinutes(3));
        order.MarkShipped("UPS", "TRK-OTHER", Now.AddMinutes(4));

        Assert.Equal(OrderStatus.Delivered, order.Status);
        Assert.Equal("DHL", order.Carrier);
        Assert.Equal("TRK-1", order.TrackingCode);
        Assert.Equal(Now.AddMinutes(3), order.UpdatedAtUtc);

        // A second delivered event is a no-op as well.
        order.MarkDelivered(Now.AddMinutes(5));
        Assert.Equal(Now.AddMinutes(3), order.UpdatedAtUtc);
        Assert.Empty(order.DomainEvents);
    }

    [Fact]
    public void Order_FulfilmentStartedWhilePendingStock_BlocksCancellationAndSurvivesStockConfirmation()
    {
        Order order = NewOrder();

        order.MarkFulfilmentStarted(Now.AddMinutes(1));
        Assert.Equal(OrderStatus.PendingStock, order.Status);
        Assert.Equal(Now.AddMinutes(1), order.FulfilmentStartedAtUtc);
        Assert.Equal(Now.AddMinutes(1), order.UpdatedAtUtc);

        Result cancel = order.Cancel("Changed my mind", Now.AddMinutes(2));
        Assert.True(cancel.IsFailure);
        Assert.Equal(OrderErrors.FulfilmentStarted, cancel.Error);
        Assert.Equal(OrderStatus.PendingStock, order.Status);

        order.ConfirmStock(Now.AddMinutes(3));
        Assert.Equal(OrderStatus.Confirmed, order.Status);
        Assert.Equal(Now.AddMinutes(1), order.FulfilmentStartedAtUtc);

        // A second fulfilment-started event changes nothing.
        order.MarkFulfilmentStarted(Now.AddMinutes(4));
        Assert.Equal(Now.AddMinutes(1), order.FulfilmentStartedAtUtc);
        Assert.Equal(Now.AddMinutes(3), order.UpdatedAtUtc);
        Assert.Empty(order.DomainEvents);
    }

    [Fact]
    public void Order_CancellationRefusedByTheWarehouse_GoesAheadAsConfirmedThenShipped()
    {
        Order order = NewOrder();
        order.ConfirmStock(Now.AddMinutes(1));
        Assert.True(order.Cancel("Changed my mind", Now.AddMinutes(2)).IsSuccess);
        Assert.Equal(OrderStatus.CancellationPending, order.Status);

        // Shipments refused the cancellation because picking had started; the order goes ahead.
        order.ConfirmStock(Now.AddMinutes(3));
        order.RejectNoStock("Ignored", Now.AddMinutes(3));
        Assert.Equal(OrderStatus.CancellationPending, order.Status);
        order.MarkFulfilmentStarted(Now.AddMinutes(4));
        Assert.Equal(OrderStatus.Confirmed, order.Status);
        Assert.Null(order.CancellationReason);
        Assert.Equal(OrderErrors.FulfilmentStarted, order.Cancel("Again", Now.AddMinutes(5)).Error);

        order.MarkShipped("DHL", "TRK-1", Now.AddMinutes(6));
        Assert.Equal(OrderStatus.Shipped, order.Status);
        order.ConfirmCancellation(Now.AddMinutes(7));
        Assert.Equal(OrderStatus.Shipped, order.Status);
    }

    [Fact]
    public void Order_DispatchOrDeliveryWhileCancellationPending_EndsTheCancellation()
    {
        Order shipped = NewOrder();
        Assert.True(shipped.Cancel("Changed my mind", Now.AddMinutes(1)).IsSuccess);
        shipped.MarkShipped("DHL", "TRK-1", Now.AddMinutes(2));
        Assert.Equal(OrderStatus.Shipped, shipped.Status);
        Assert.Null(shipped.CancellationReason);

        Order delivered = NewOrder();
        Assert.True(delivered.Cancel("Changed my mind", Now.AddMinutes(1)).IsSuccess);
        delivered.MarkDelivered(Now.AddMinutes(2));
        Assert.Equal(OrderStatus.Delivered, delivered.Status);
        Assert.Null(delivered.CancellationReason);
    }

    [Fact]
    public void OrderCancellation_IsAcceptedOnlyBeforeTheWarehouseStartsPicking()
    {
        Guid orderId = Guid.NewGuid();
        OrderCancellation early = OrderCancellation.Decide(orderId, "ORD-1", null, Now)!;
        Assert.Equal(orderId, early.OrderId);
        OrderCancellationAcceptedDomainEvent accepted =
            Assert.IsType<OrderCancellationAcceptedDomainEvent>(Assert.Single(early.DomainEvents));
        Assert.Equal(("ORD-1", orderId), (accepted.OrderNumber, accepted.OrderId));

        Shipment pending = Shipment.Create(orderId, "ORD-1", "Bob", "2 St", "NYC", "USA", "10001", [], Now);
        Assert.NotNull(OrderCancellation.Decide(orderId, "ORD-1", pending, Now));
        Assert.Equal(ShipmentStatus.Cancelled, pending.Status);

        Shipment picking = Shipment.Create(orderId, "ORD-1", "Bob", "2 St", "NYC", "USA", "10001", [], Now);
        Assert.True(picking.StartPicking(Now).IsSuccess);
        Assert.Null(OrderCancellation.Decide(orderId, "ORD-1", picking, Now));
        Assert.Equal(ShipmentStatus.Picking, picking.Status);
    }

    [Fact]
    public void Order_AmountsBeyondTheMoneyColumns_AreRefused()
    {
        Result<Order> tooLargeLine = Order.Create(
            Guid.NewGuid(), "Liam Buyer", "buyer@example.com", "1 St", "Austin", "USA", "78701", "USD",
            [new OrderLineSnapshot(Guid.NewGuid(), "SKU-1", "Switch", 2, 5_000_000_000_000_000m)],
            Now);
        Assert.Equal(OrderErrors.AmountTooLarge, tooLargeLine.Error);

        Result<Order> tooLargeTotal = Order.Create(
            Guid.NewGuid(), "Liam Buyer", "buyer@example.com", "1 St", "Austin", "USA", "78701", "USD",
            [
                new OrderLineSnapshot(Guid.NewGuid(), "SKU-1", "Switch", 1, Order.MaxAmount),
                new OrderLineSnapshot(Guid.NewGuid(), "SKU-2", "Router", 1, 0.01m)
            ],
            Now);
        Assert.Equal(OrderErrors.AmountTooLarge, tooLargeTotal.Error);

        Result<Order> atTheLimit = Order.Create(
            Guid.NewGuid(), "Liam Buyer", "buyer@example.com", "1 St", "Austin", "USA", "78701", "USD",
            [new OrderLineSnapshot(Guid.NewGuid(), "SKU-1", "Switch", 1, Order.MaxAmount)],
            Now);
        Assert.Equal(Order.MaxAmount, atTheLimit.ValueOrThrow.TotalAmount);
    }

    [Theory]
    [InlineData(OrderStatus.Cancelled)]
    [InlineData(OrderStatus.StockRejected)]
    public void Order_CancelledOrStockRejected_IgnoresAllShipmentEvents(OrderStatus closedStatus)
    {
        Order order = NewOrder();
        if (closedStatus == OrderStatus.Cancelled)
        {
            Assert.True(order.Cancel("Changed my mind", Now.AddMinutes(1)).IsSuccess);
            order.ConfirmCancellation(Now.AddMinutes(1));
            order.ClearDomainEvents();
        }
        else
        {
            order.RejectNoStock("Out of stock", Now.AddMinutes(1));
        }

        Assert.Equal(closedStatus, order.Status);

        order.MarkFulfilmentStarted(Now.AddMinutes(2));
        order.MarkShipped("DHL", "TRK-1", Now.AddMinutes(3));
        order.MarkDelivered(Now.AddMinutes(4));

        Assert.Equal(closedStatus, order.Status);
        Assert.Null(order.FulfilmentStartedAtUtc);
        Assert.Null(order.Carrier);
        Assert.Null(order.TrackingCode);
        Assert.Equal(Now.AddMinutes(1), order.UpdatedAtUtc);
        Assert.Empty(order.DomainEvents);
    }

    [Fact]
    public void Shipment_CoverAllTransitionGuardsDefaultsAndErrors()
    {
        Shipment shipment = Shipment.Create(
            Guid.NewGuid(),
            "ORD-20261203-AAAAAAAA",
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
            Guid.NewGuid(), "ORD-2", "Bob", "2 St", "NYC", "USA", "10001", [], Now);
        Assert.True(cancellable.CancelBeforeFulfilment(Now).IsSuccess);
        Assert.True(cancellable.CancelBeforeFulfilment(Now).IsSuccess);
        Assert.Equal(ShipmentStatus.Cancelled, cancellable.Status);

        // Once picking starts the shipment can no longer be cancelled
        Shipment picking = Shipment.Create(
            Guid.NewGuid(), "ORD-3", "Bob", "2 St", "NYC", "USA", "10001", [], Now);
        Assert.True(picking.StartPicking(Now).IsSuccess);
        Assert.True(picking.CancelBeforeFulfilment(Now).IsFailure);
        Assert.Equal(ShipmentStatus.Picking, picking.Status);

        Assert.Equal(ErrorType.NotFound, ShipmentErrors.NotFound(Guid.NewGuid()).Type);
        Assert.Equal(ErrorType.Conflict, ShipmentErrors.InvalidTransition(ShipmentStatus.Delivered, "cancel").Type);
    }

    private static Order NewOrder()
    {
        Order order = Order.Create(
            Guid.NewGuid(), "Liam Buyer", "buyer@example.com",
            "1 St", "Austin", "USA", "78701", "USD",
            [new OrderLineSnapshot(Guid.NewGuid(), "SKU-1", "Switch", 1, 100m)],
            Now).ValueOrThrow;
        order.ClearDomainEvents();
        return order;
    }
}
