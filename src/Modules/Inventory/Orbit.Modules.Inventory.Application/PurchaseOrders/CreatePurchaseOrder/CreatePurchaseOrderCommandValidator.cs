using FluentValidation;
using Orbit.Modules.Inventory.Domain.PurchaseOrders;

namespace Orbit.Modules.Inventory.Application.PurchaseOrders.CreatePurchaseOrder;

internal sealed class CreatePurchaseOrderCommandValidator : AbstractValidator<CreatePurchaseOrderCommand>
{
    public CreatePurchaseOrderCommandValidator()
    {
        RuleFor(c => c.ProductId).NotEmpty();
        RuleFor(c => c.Supplier).Must(PurchaseOrder.IsValidSupplier)
            .WithMessage($"Supplier must be between 1 and {PurchaseOrder.SupplierMaxLength} characters.");
        RuleFor(c => c.Quantity).InclusiveBetween(1, PurchaseOrder.MaxQuantity);
    }
}
