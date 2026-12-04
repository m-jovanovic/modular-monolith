using FluentValidation;

namespace Orbit.Modules.Catalog.Application.Categories.CreateCategory;

internal sealed class CreateCategoryCommandValidator : AbstractValidator<CreateCategoryCommand>
{
    public CreateCategoryCommandValidator()
    {
        RuleFor(c => c.Slug).NotEmpty().MaximumLength(80).Matches("^[a-zA-Z0-9-]+$");
        RuleFor(c => c.Name).NotEmpty().MaximumLength(120);
        RuleFor(c => c.Description).MaximumLength(500);
    }
}
