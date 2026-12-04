using FluentValidation;

namespace Orbit.Modules.Inventory.Application.Stock.ProvisionStockItem;

internal sealed class ProvisionStockItemCommandValidator : AbstractValidator<ProvisionStockItemCommand>
{
    public ProvisionStockItemCommandValidator()
    {
        RuleFor(c => c.ProductId).NotEmpty();
        RuleFor(c => c.Sku).NotEmpty();
        RuleFor(c => c.ProductName).NotEmpty();
        RuleFor(c => c.InitialQuantity).GreaterThanOrEqualTo(0);
        RuleFor(c => c.ReorderThreshold).GreaterThanOrEqualTo(0);
    }
}
