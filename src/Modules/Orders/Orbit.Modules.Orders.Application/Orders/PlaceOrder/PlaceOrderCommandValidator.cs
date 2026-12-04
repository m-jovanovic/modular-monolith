using FluentValidation;

namespace Orbit.Modules.Orders.Application.Orders.PlaceOrder;

internal sealed class PlaceOrderCommandValidator : AbstractValidator<PlaceOrderCommand>
{
    public PlaceOrderCommandValidator()
    {
        RuleFor(c => c.CustomerId).NotEmpty();
        RuleFor(c => c.FallbackCustomerName).Must(name => name is null || name.Trim().EnumerateRunes().Count() <= 200)
            .WithMessage("Recipient name must be at most 200 characters.");
        RuleFor(c => c.ShippingStreet).NotEmpty().MaximumLength(250);
        RuleFor(c => c.ShippingCity).NotEmpty().MaximumLength(100);
        RuleFor(c => c.ShippingCountry).NotEmpty().MaximumLength(100);
        RuleFor(c => c.ShippingPostalCode).NotEmpty().MaximumLength(30);
        RuleFor(c => c.Items).NotEmpty();
        RuleForEach(c => c.Items).ChildRules(line =>
        {
            line.RuleFor(x => x.ProductId).NotEmpty();
            line.RuleFor(x => x.Quantity).GreaterThan(0).LessThanOrEqualTo(10_000);
        });
    }
}
