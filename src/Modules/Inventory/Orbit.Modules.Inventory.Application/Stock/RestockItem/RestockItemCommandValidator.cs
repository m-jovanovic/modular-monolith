using FluentValidation;

namespace Orbit.Modules.Inventory.Application.Stock.RestockItem;

internal sealed class RestockItemCommandValidator : AbstractValidator<RestockItemCommand>
{
    public RestockItemCommandValidator()
    {
        RuleFor(c => c.ProductId).NotEmpty();
        RuleFor(c => c.Quantity).GreaterThan(0);
        RuleFor(c => c.Reference).MaximumLength(250);
    }
}
