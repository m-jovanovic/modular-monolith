using FluentValidation;

namespace Orbit.Modules.Shipments.Application.Shipments.StartShipmentPicking;

internal sealed class StartShipmentPickingCommandValidator : AbstractValidator<StartShipmentPickingCommand>
{
    public StartShipmentPickingCommandValidator() => RuleFor(c => c.ShipmentId).NotEmpty();
}
