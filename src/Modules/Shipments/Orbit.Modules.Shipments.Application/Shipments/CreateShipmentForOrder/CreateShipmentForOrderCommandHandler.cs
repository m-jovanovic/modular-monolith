using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Shipments.Domain.Abstractions;
using Orbit.Modules.Shipments.Domain.Shipments;

namespace Orbit.Modules.Shipments.Application.Shipments.CreateShipmentForOrder;

internal sealed class CreateShipmentForOrderCommandHandler(
    IShipmentRepository shipmentRepository,
    IDateTimeProvider dateTimeProvider,
    IShipmentsUnitOfWork unitOfWork) : ICommandHandler<CreateShipmentForOrderCommand, Guid>
{
    public async Task<Result<Guid>> Handle(
        CreateShipmentForOrderCommand command,
        CancellationToken cancellationToken = default)
    {
        await shipmentRepository.LockOrderAsync(command.OrderId, cancellationToken);
        if (await shipmentRepository.WasOrderCancelledAsync(command.OrderId, cancellationToken))
        {
            return Guid.Empty;
        }

        Shipment? existing = await shipmentRepository.GetByOrderIdAsync(command.OrderId, cancellationToken);
        if (existing is not null)
        {
            return existing.Id;
        }

        Shipment shipment = Shipment.Create(
            command.OrderId,
            command.OrderNumber,
            command.RecipientName,
            command.ShippingStreet,
            command.ShippingCity,
            command.ShippingCountry,
            command.ShippingPostalCode,
            command.Items,
            dateTimeProvider.UtcNow,
            command.CustomerId);

        shipmentRepository.Insert(shipment);
        await unitOfWork.SaveChangesAsync(cancellationToken);

        return shipment.Id;
    }
}
