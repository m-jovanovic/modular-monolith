using FluentValidation;

namespace Orbit.Modules.Orders.Application.Orders.CancelOrder;

internal sealed class CancelOrderCommandValidator : AbstractValidator<CancelOrderCommand>
{
    public CancelOrderCommandValidator()
    {
        RuleFor(c => c.OrderId).NotEmpty();
        RuleFor(c => c.Reason).MaximumLength(500);
    }
}
