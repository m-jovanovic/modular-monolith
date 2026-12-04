using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Shipments.Domain.Abstractions;
using Orbit.Modules.Shipments.Domain.Shipments;

namespace Orbit.Modules.Shipments.Application.Shipments.ConfirmShipmentDelivery;

internal sealed class ConfirmShipmentDeliveryCommandHandler(
    IShipmentRepository shipmentRepository,
    IDateTimeProvider dateTimeProvider,
    IShipmentsUnitOfWork unitOfWork) : ICommandHandler<ConfirmShipmentDeliveryCommand>
{
    public async Task<Result> Handle(
        ConfirmShipmentDeliveryCommand command,
        CancellationToken cancellationToken = default)
    {
        Shipment? shipment = await shipmentRepository.GetByIdAsync(command.ShipmentId, cancellationToken);
        if (shipment is null)
        {
            return Result.Failure(ShipmentErrors.NotFound(command.ShipmentId));
        }

        Result result = shipment.ConfirmDelivery(dateTimeProvider.UtcNow);
        if (result.IsFailure)
        {
            return result;
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}
