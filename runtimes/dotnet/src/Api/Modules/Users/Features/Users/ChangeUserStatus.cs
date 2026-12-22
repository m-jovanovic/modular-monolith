using FluentValidation;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Microsoft.Extensions.Caching.Memory;
using ModularMonolith.Common;
using ModularMonolith.Common.Auth;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;
using ModularMonolith.Modules.Users.Database;
using ModularMonolith.Modules.Users.Domain.Users;

namespace ModularMonolith.Modules.Users.Features.Users;

public sealed record ChangeUserStatusCommand(Guid UserId, bool? IsActive);

/// <summary>
/// Deactivates a user, who can then neither sign in nor use a token they already have, or activates them again.
/// </summary>
internal sealed class ChangeUserStatusCommandHandler(
    IMemoryCache memoryCache,
    IValidator<ChangeUserStatusCommand> validator,
    UsersDb db)
{
    public async Task<Result> Handle(ChangeUserStatusCommand command, CancellationToken cancellationToken = default)
    {
        if (await validator.ValidateToErrorAsync(command, cancellationToken) is Error validationError)
        {
            return validationError;
        }

        bool isActive = command.IsActive == true;
        return await db.Session.InTransactionAsync(
            async () =>
            {
                bool otherAdministrators = await db.LockOtherAdministratorsAsync(command.UserId, cancellationToken);
                User? user = await db.GetForUpdateAsync(command.UserId, cancellationToken);
                if (user is null)
                {
                    return Result.Failure(UserErrors.NotFound(command.UserId));
                }

                if (!isActive && user.IsActiveAdministrator && !otherAdministrators)
                {
                    return Result.Failure(UserErrors.LastAdministrator);
                }

                user.SetActive(isActive);
                await db.UpdateStatusAsync(user, cancellationToken);
                db.Session.AfterCommit(() => PermissionCache.Evict(memoryCache, user.IdentityId));
                return Result.Success();
            },
            cancellationToken);
    }
}

internal sealed class ChangeUserStatusCommandValidator : AbstractValidator<ChangeUserStatusCommand>
{
    public ChangeUserStatusCommandValidator()
    {
        RuleFor(c => c.UserId).NotEmpty();
        RuleFor(c => c.IsActive).NotNull();
    }
}

internal static class ChangeUserStatusEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPut("api/users/{id:guid}/status", async (
            Guid id,
            Request request,
            ChangeUserStatusCommandHandler handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(
                new ChangeUserStatusCommand(id, request.IsActive),
                cancellationToken);

            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyUser)
        .WithTags(Tags.Users);
    }

    internal sealed record Request(bool? IsActive);
}
