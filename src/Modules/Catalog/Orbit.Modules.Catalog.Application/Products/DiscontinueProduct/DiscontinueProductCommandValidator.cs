using FluentValidation;

namespace Orbit.Modules.Catalog.Application.Products.DiscontinueProduct;

internal sealed class DiscontinueProductCommandValidator : AbstractValidator<DiscontinueProductCommand>
{
    public DiscontinueProductCommandValidator() => RuleFor(c => c.ProductId).NotEmpty();
}
