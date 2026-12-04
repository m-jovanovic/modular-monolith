using FluentValidation;

namespace Orbit.Modules.Shipments.Application.Shipments.ConfirmShipmentDelivery;

internal sealed class ConfirmShipmentDeliveryCommandValidator : AbstractValidator<ConfirmShipmentDeliveryCommand>
{
    public ConfirmShipmentDeliveryCommandValidator() => RuleFor(c => c.ShipmentId).NotEmpty();
}
