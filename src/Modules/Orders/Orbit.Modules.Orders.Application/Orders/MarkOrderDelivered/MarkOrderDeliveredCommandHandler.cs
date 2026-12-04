using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Orders.Domain.Abstractions;
using Orbit.Modules.Orders.Domain.Orders;

namespace Orbit.Modules.Orders.Application.Orders.MarkOrderDelivered;

internal sealed class MarkOrderDeliveredCommandHandler(
    IOrderRepository orderRepository,
    IDateTimeProvider dateTimeProvider,
    IOrdersUnitOfWork unitOfWork) : ICommandHandler<MarkOrderDeliveredCommand>
{
    public async Task<Result> Handle(MarkOrderDeliveredCommand command, CancellationToken cancellationToken = default)
    {
        Order? order = await orderRepository.GetByIdAsync(command.OrderId, cancellationToken);
        if (order is null)
        {
            return Result.Success();
        }

        order.MarkDelivered(dateTimeProvider.UtcNow);
        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}
