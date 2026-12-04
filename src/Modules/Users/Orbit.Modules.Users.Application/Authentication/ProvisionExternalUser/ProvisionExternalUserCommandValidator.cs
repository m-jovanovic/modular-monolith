using FluentValidation;

namespace Orbit.Modules.Users.Application.Authentication.ProvisionExternalUser;

internal sealed class ProvisionExternalUserCommandValidator : AbstractValidator<ProvisionExternalUserCommand>
{
    public ProvisionExternalUserCommandValidator()
    {
        RuleFor(c => c.IdentityId).NotEmpty().MaximumLength(128);
        RuleFor(c => c.Email).NotEmpty().MaximumLength(256);
        RuleFor(c => c.FirstName).NotEmpty().MaximumLength(100);
        RuleFor(c => c.LastName).NotEmpty().MaximumLength(100);
    }
}
