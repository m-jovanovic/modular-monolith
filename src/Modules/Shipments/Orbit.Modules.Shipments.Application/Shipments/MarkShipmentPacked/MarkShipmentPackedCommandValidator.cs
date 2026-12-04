using FluentValidation;

namespace Orbit.Modules.Shipments.Application.Shipments.MarkShipmentPacked;

internal sealed class MarkShipmentPackedCommandValidator : AbstractValidator<MarkShipmentPackedCommand>
{
    public MarkShipmentPackedCommandValidator() => RuleFor(c => c.ShipmentId).NotEmpty();
}
