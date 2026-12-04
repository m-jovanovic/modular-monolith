using FluentValidation;

namespace Orbit.Modules.Inventory.Application.PurchaseOrders.CancelPurchaseOrder;

internal sealed class CancelPurchaseOrderCommandValidator : AbstractValidator<CancelPurchaseOrderCommand>
{
    public CancelPurchaseOrderCommandValidator()
    {
        RuleFor(c => c.Id).NotEmpty();
    }
}
