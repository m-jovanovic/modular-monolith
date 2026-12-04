using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Inventory.Domain.Abstractions;
using Orbit.Modules.Inventory.Domain.PurchaseOrders;
using Orbit.Modules.Inventory.Domain.Stock;

namespace Orbit.Modules.Inventory.Application.PurchaseOrders.CreatePurchaseOrder;

internal sealed class CreatePurchaseOrderCommandHandler(
    IPurchaseOrderRepository orders,
    IStockRepository stock,
    IDateTimeProvider clock,
    IInventoryUnitOfWork unitOfWork) : ICommandHandler<CreatePurchaseOrderCommand, Guid>
{
    public Task<Result<Guid>> Handle(CreatePurchaseOrderCommand command, CancellationToken cancellationToken = default) =>
        unitOfWork.RunInTransactionAsync(() => CreateAsync(command, cancellationToken), cancellationToken);

    private async Task<Result<Guid>> CreateAsync(CreatePurchaseOrderCommand command, CancellationToken cancellationToken)
    {
        var locked = await stock.GetByProductIdsForUpdateAsync([command.ProductId], cancellationToken);
        if (!locked.TryGetValue(command.ProductId, out StockItem? item))
        {
            return InventoryErrors.StockItemNotFound(command.ProductId);
        }

        if (item.IsDiscontinued)
        {
            return PurchaseOrderErrors.Discontinued;
        }

        Result<PurchaseOrder> result = PurchaseOrder.Open(item.ProductId, command.Supplier, command.Quantity, clock.UtcNow);
        if (result is not PurchaseOrder order)
        {
            return result.Error;
        }

        orders.Insert(order);
        await unitOfWork.SaveChangesAsync(cancellationToken);
        return order.Id;
    }
}
