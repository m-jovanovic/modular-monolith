using FluentValidation;
using Orbit.Modules.Inventory.Domain.PurchaseOrders;

namespace Orbit.Modules.Inventory.Application.PurchaseOrders.ReceivePurchaseOrder;

internal sealed class ReceivePurchaseOrderCommandValidator : AbstractValidator<ReceivePurchaseOrderCommand>
{
    public ReceivePurchaseOrderCommandValidator()
    {
        RuleFor(c => c.Id).NotEmpty();
        RuleFor(c => c.Quantity).InclusiveBetween(1, PurchaseOrder.MaxQuantity);
        RuleFor(c => c.ReceiptReference).NotEmpty().MaximumLength(PurchaseOrder.ReferenceMaxLength);
    }
}
