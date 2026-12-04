using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Orders.Domain.Abstractions;
using Orbit.Modules.Orders.Domain.Orders;

namespace Orbit.Modules.Orders.Application.Orders.RejectOrderStock;

internal sealed class RejectOrderStockCommandHandler(
    IOrderRepository orderRepository,
    IDateTimeProvider dateTimeProvider,
    IOrdersUnitOfWork unitOfWork) : ICommandHandler<RejectOrderStockCommand>
{
    public async Task<Result> Handle(RejectOrderStockCommand command, CancellationToken cancellationToken = default)
    {
        Order? order = await orderRepository.GetByIdAsync(command.OrderId, cancellationToken);
        if (order is null)
        {
            return Result.Success();
        }

        order.RejectNoStock(command.Reason, dateTimeProvider.UtcNow);
        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}
