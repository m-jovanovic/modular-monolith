using FluentValidation;

namespace Orbit.Modules.Users.Application.Users.ChangeUserRole;

internal sealed class ChangeUserRoleCommandValidator : AbstractValidator<ChangeUserRoleCommand>
{
    public ChangeUserRoleCommandValidator()
    {
        RuleFor(c => c.UserId).NotEmpty();
        RuleFor(c => c.RoleName).NotEmpty().MaximumLength(50);
    }
}
