using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Orders.Domain.Abstractions;
using Orbit.Modules.Orders.Domain.Orders;

namespace Orbit.Modules.Orders.Application.Orders.ConfirmOrderStock;

internal sealed class ConfirmOrderStockCommandHandler(
    IOrderRepository orderRepository,
    IDateTimeProvider dateTimeProvider,
    IOrdersUnitOfWork unitOfWork) : ICommandHandler<ConfirmOrderStockCommand>
{
    public async Task<Result> Handle(ConfirmOrderStockCommand command, CancellationToken cancellationToken = default)
    {
        Order? order = await orderRepository.GetByIdAsync(command.OrderId, cancellationToken);
        if (order is null)
        {
            return Result.Success();
        }

        order.ConfirmStock(dateTimeProvider.UtcNow);
        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}
