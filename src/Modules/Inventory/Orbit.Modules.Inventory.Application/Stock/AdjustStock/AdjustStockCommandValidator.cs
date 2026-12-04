using FluentValidation;

namespace Orbit.Modules.Inventory.Application.Stock.AdjustStock;

internal sealed class AdjustStockCommandValidator : AbstractValidator<AdjustStockCommand>
{
    public AdjustStockCommandValidator()
    {
        RuleFor(c => c.ProductId).NotEmpty();
        RuleFor(c => c.Reason).NotEmpty().MaximumLength(250);
    }
}
