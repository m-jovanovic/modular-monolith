using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Shipments.Domain.Abstractions;
using Orbit.Modules.Shipments.Domain.Shipments;

namespace Orbit.Modules.Shipments.Application.Shipments.CancelShipmentByOrder;

internal sealed class CancelShipmentByOrderCommandHandler(
    IShipmentRepository shipmentRepository,
    IDateTimeProvider dateTimeProvider,
    IShipmentsUnitOfWork unitOfWork) : ICommandHandler<CancelShipmentByOrderCommand>
{
    public async Task<Result> Handle(
        CancelShipmentByOrderCommand command,
        CancellationToken cancellationToken = default)
    {
        await shipmentRepository.LockOrderAsync(command.OrderId, cancellationToken);
        await shipmentRepository.RecordCancellationAsync(command.OrderId, cancellationToken);

        Shipment? shipment = await shipmentRepository.GetByOrderIdAsync(command.OrderId, cancellationToken);
        if (shipment is null)
        {
            return Result.Success();
        }

        Result result = shipment.CancelBeforeDispatch(dateTimeProvider.UtcNow);
        if (result.IsFailure)
        {
            // If already dispatched, keep shipment active and preserve warehouse integrity.
            return Result.Success();
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}
