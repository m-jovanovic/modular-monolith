using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Orders.Domain.Abstractions;
using Orbit.Modules.Orders.Domain.Orders;

namespace Orbit.Modules.Orders.Application.Orders.MarkOrderShipped;

internal sealed class MarkOrderShippedCommandHandler(
    IOrderRepository orderRepository,
    IDateTimeProvider dateTimeProvider,
    IOrdersUnitOfWork unitOfWork) : ICommandHandler<MarkOrderShippedCommand>
{
    public async Task<Result> Handle(MarkOrderShippedCommand command, CancellationToken cancellationToken = default)
    {
        Order? order = await orderRepository.GetByIdAsync(command.OrderId, cancellationToken);
        if (order is null)
        {
            return Result.Success();
        }

        order.MarkShipped(command.Carrier, command.TrackingCode, dateTimeProvider.UtcNow);
        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}
