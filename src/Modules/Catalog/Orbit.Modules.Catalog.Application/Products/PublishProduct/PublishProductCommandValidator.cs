using FluentValidation;

namespace Orbit.Modules.Catalog.Application.Products.PublishProduct;

internal sealed class PublishProductCommandValidator : AbstractValidator<PublishProductCommand>
{
    public PublishProductCommandValidator() => RuleFor(c => c.ProductId).NotEmpty();
}
