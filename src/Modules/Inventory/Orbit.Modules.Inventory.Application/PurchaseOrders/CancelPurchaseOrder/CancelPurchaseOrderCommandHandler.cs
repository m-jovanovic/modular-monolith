using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Inventory.Domain.Abstractions;
using Orbit.Modules.Inventory.Domain.PurchaseOrders;

namespace Orbit.Modules.Inventory.Application.PurchaseOrders.CancelPurchaseOrder;

internal sealed class CancelPurchaseOrderCommandHandler(
    IPurchaseOrderRepository orders,
    IDateTimeProvider clock,
    IInventoryUnitOfWork unitOfWork) : ICommandHandler<CancelPurchaseOrderCommand>
{
    public Task<Result> Handle(CancelPurchaseOrderCommand command, CancellationToken cancellationToken = default) =>
        unitOfWork.RunInTransactionAsync(() => CancelAsync(command, cancellationToken), cancellationToken);

    private async Task<Result> CancelAsync(CancelPurchaseOrderCommand command, CancellationToken cancellationToken)
    {
        PurchaseOrder? order = await orders.GetForUpdateAsync(command.Id, cancellationToken);
        if (order is null)
        {
            return PurchaseOrderErrors.NotFound;
        }

        Result result = order.Cancel(clock.UtcNow);
        if (result.IsSuccess)
        {
            await unitOfWork.SaveChangesAsync(cancellationToken);
        }

        return result;
    }
}
