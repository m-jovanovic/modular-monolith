using FluentValidation;
using Orbit.Modules.Inventory.Domain.PurchaseOrders;

namespace Orbit.Modules.Inventory.Application.PurchaseOrders.CreatePurchaseOrder;

internal sealed class CreatePurchaseOrderCommandValidator : AbstractValidator<CreatePurchaseOrderCommand>
{
    public CreatePurchaseOrderCommandValidator()
    {
        RuleFor(c => c.ProductId).NotEmpty();
        RuleFor(c => c.Supplier).NotEmpty().MaximumLength(PurchaseOrder.SupplierMaxLength);
        RuleFor(c => c.Quantity).InclusiveBetween(1, PurchaseOrder.MaxQuantity);
    }
}
