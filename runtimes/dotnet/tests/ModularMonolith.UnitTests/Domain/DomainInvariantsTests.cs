using ModularMonolith.Common.Domain;
using ModularMonolith.Modules.Inventory.Domain.Stock;
using Xunit;

namespace ModularMonolith.UnitTests.Domain;

public sealed class DomainInvariantsTests
{
    private static readonly DateTime Now = new(2026, 12, 2, 10, 0, 0, DateTimeKind.Utc);

    [Fact]
    public void StockItem_ReserveReleaseAndDispatch_MaintainsExactQuantitiesAndLowStockSignal()
    {
        (StockItem item, _) = StockItem.Provision(Guid.NewGuid(), "GPU-01", "Tensor Card", 5, 2, Now);

        // Reserve 3 -> Available drops from 5 to 2 (at reorder threshold 2 -> raises LowStockDetectedDomainEvent)
        Result<StockMovement> reserve = item.Reserve(3, "ORD-1001", Now);
        Assert.True(reserve.IsSuccess);
        Assert.Equal(5, item.QuantityOnHand);
        Assert.Equal(3, item.QuantityReserved);
        Assert.Equal(2, item.AvailableQuantity);
        Assert.Contains(item.DomainEvents, e => e is LowStockDetectedDomainEvent);

        // Attempting to reserve 3 more fails with Conflict
        Result<StockMovement> overReserve = item.Reserve(3, "ORD-1002", Now);
        Assert.True(overReserve.IsFailure);
        Assert.Equal(ErrorType.Conflict, overReserve.Error.Type);

        // Commit dispatch of 2 units -> OnHand = 3, Reserved = 1, Available = 2
        item.CommitDispatch(2, "SHP-1001", Now);
        Assert.Equal(3, item.QuantityOnHand);
        Assert.Equal(1, item.QuantityReserved);
        Assert.Equal(2, item.AvailableQuantity);

        // Release remaining 1 reserved unit -> OnHand = 3, Reserved = 0, Available = 3
        item.ReleaseReservation(1, "ORD-1001", Now);
        Assert.Equal(3, item.QuantityOnHand);
        Assert.Equal(0, item.QuantityReserved);
        Assert.Equal(3, item.AvailableQuantity);
    }

    [Fact]
    public void Result_CSharp15Union_SupportsExhaustiveSwitchAndIUnionContract()
    {
        Guid orderId = Guid.NewGuid();
        Result<Guid> okResult = orderId;
        Result<Guid> failResult = Error.Conflict("Orders.Duplicate", "Duplicate order.");


        string matchedOk = okResult switch
        {
            Guid id => $"ok:{id}",
            Error err => $"err:{err.Code}"
        };
        string matchedErr = failResult switch
        {
            Guid id => $"ok:{id}",
            Error err => $"err:{err.Code}"
        };

        Assert.Equal($"ok:{orderId}", matchedOk);
        Assert.Equal("err:Orders.Duplicate", matchedErr);

        Result unitFromGeneric = failResult;
        string matchedUnit = unitFromGeneric switch
        {
            Ok => "ok",
            Error err => err.Code
        };
        Assert.Equal("Orders.Duplicate", matchedUnit);
    }
}
