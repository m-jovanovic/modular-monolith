using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Inventory.Domain.Abstractions;
using Orbit.Modules.Inventory.Domain.PurchaseOrders;
using Orbit.Modules.Inventory.Domain.Stock;

namespace Orbit.Modules.Inventory.Application.PurchaseOrders.ReceivePurchaseOrder;

internal sealed class ReceivePurchaseOrderCommandHandler(
    IPurchaseOrderRepository orders,
    IStockRepository stock,
    IDateTimeProvider clock,
    IInventoryUnitOfWork unitOfWork) : ICommandHandler<ReceivePurchaseOrderCommand>
{
    public Task<Result> Handle(ReceivePurchaseOrderCommand command, CancellationToken cancellationToken = default) =>
        unitOfWork.RunInTransactionAsync(() => ReceiveAsync(command, cancellationToken), cancellationToken);

    private async Task<Result> ReceiveAsync(ReceivePurchaseOrderCommand command, CancellationToken cancellationToken)
    {
        PurchaseOrder? order = await orders.GetForUpdateAsync(command.Id, cancellationToken);
        if (order is null)
        {
            return PurchaseOrderErrors.NotFound;
        }

        string reference = command.ReceiptReference.Trim();
        PurchaseOrderReceipt? previous = await orders.GetReceiptAsync(order.Id, reference, cancellationToken);
        if (previous is not null)
        {
            return previous.Quantity == command.Quantity ? Result.Success() : PurchaseOrderErrors.DuplicateReference;
        }

        DateTime now = clock.UtcNow;
        var locked = await stock.GetByProductIdsForUpdateAsync([order.ProductId], cancellationToken);
        StockItem item = locked[order.ProductId];
        if (item.IsDiscontinued)
        {
            return PurchaseOrderErrors.Discontinued;
        }

        if (item.QuantityOnHand > int.MaxValue - command.Quantity)
        {
            return PurchaseOrderErrors.StockCapacityExceeded;
        }

        Result<PurchaseOrderReceipt> receipt = order.Receive(reference, command.Quantity, now);
        if (receipt is not PurchaseOrderReceipt newReceipt)
        {
            return receipt.Error;
        }

        Result<StockMovement> movement = item.Restock(command.Quantity, reference, now);
        if (movement is not StockMovement restock)
        {
            return movement.Error;
        }

        orders.InsertReceipt(newReceipt);
        stock.InsertMovement(restock);
        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}
