using FluentValidation;

namespace Orbit.Modules.Shipments.Application.Shipments.DispatchShipment;

internal sealed class DispatchShipmentCommandValidator : AbstractValidator<DispatchShipmentCommand>
{
    public DispatchShipmentCommandValidator()
    {
        RuleFor(c => c.ShipmentId).NotEmpty();
        RuleFor(c => c.Carrier).NotEmpty().MaximumLength(80);
        RuleFor(c => c.TrackingCode).MaximumLength(80);
    }
}
