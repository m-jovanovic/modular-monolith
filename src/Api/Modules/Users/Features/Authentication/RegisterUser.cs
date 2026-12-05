using FluentValidation;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Configuration;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Common.Outbox;
using ModularMonolith.Common.Web;
using ModularMonolith.Modules.Users.Contracts;
using ModularMonolith.Modules.Users.Database;
using ModularMonolith.Modules.Users.Domain.Users;
using ModularMonolith.Modules.Users.Features.Users;

namespace ModularMonolith.Modules.Users.Features.Authentication;

public sealed record RegisterUserCommand(
    string Email,
    string Password,
    string FirstName,
    string LastName,
    string? RoleName = null);

internal sealed class RegisterUserCommandHandler(
    TimeProvider timeProvider,
    IValidator<RegisterUserCommand> validator,
    UsersDbContext dbContext)
{
    public async Task<Result<Guid>> Handle(RegisterUserCommand command, CancellationToken cancellationToken = default)
    {
        if (await validator.ValidateToErrorAsync(command, cancellationToken) is Error validationError)
        {
            return validationError;
        }

        string normalizedEmail = command.Email.Trim().ToLowerInvariant();
        if (await dbContext.Users.AnyAsync(u => u.Email == normalizedEmail, cancellationToken))
        {
            return Result.Failure<Guid>(UserErrors.EmailAlreadyInUse);
        }

        Role targetRole = string.IsNullOrWhiteSpace(command.RoleName)
            ? Role.Customer
            : Role.FromName(command.RoleName.Trim())!;

        if (targetRole is null)
        {
            return Result.Failure<Guid>(UserErrors.InvalidRole(command.RoleName!));
        }

        string passwordHash = PasswordHasher.Hash(command.Password);
        Result<User> createResult = User.Create(
            normalizedEmail,
            command.FirstName,
            command.LastName,
            passwordHash,
            targetRole,
            timeProvider.GetUtcNow().UtcDateTime);

        if (createResult is not User newUser)
        {
            return createResult.Error;
        }

        dbContext.AddUser(newUser);
        await dbContext.SaveChangesAsync(cancellationToken);

        return newUser.Id;
    }
}

internal sealed class RegisterUserCommandValidator : AbstractValidator<RegisterUserCommand>
{
    public RegisterUserCommandValidator()
    {
        RuleFor(c => c.Email).NotEmpty().EmailAddress().MaximumLength(256);
        RuleFor(c => c.Password).NotEmpty().MinimumLength(8).MaximumLength(128);
        RuleFor(c => c.FirstName).NotEmpty().MaximumLength(100);
        RuleFor(c => c.LastName).NotEmpty().MaximumLength(100);
    }
}

internal static class RegisterUserEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/users/register", async (
            Request request,
            IConfiguration configuration,
            RegisterUserCommandHandler handler,
            CancellationToken cancellationToken) =>
        {
            if (string.Equals(configuration["Authentication:Mode"], "Oidc", StringComparison.OrdinalIgnoreCase))
            {
                return ApiResults.Problem(Result.Failure(Error.Problem(
                    "Users.LocalAuthDisabled",
                    "Local password registration is disabled when Authentication:Mode is set to 'Oidc'. Authenticate via your configured Identity Provider.")));
            }

            Result<Guid> result = await handler.Handle(
                new RegisterUserCommand(
                    request.Email,
                    request.Password,
                    request.FirstName,
                    request.LastName),
                cancellationToken);

            return result.Match(
                id => Results.Created($"/api/users/{id}", new { userId = id }),
                ApiResults.Problem);
        })
        .AllowAnonymous()
        .WithTags(Tags.Users);
    }

    internal sealed record Request(string Email, string Password, string FirstName, string LastName);
}

internal sealed class UserRegisteredDomainEventHandler(
    GetUserQueryHandler getUserHandler,
    IEventBus eventBus) : DomainEventHandler<UserRegisteredDomainEvent>
{
    public override async Task Handle(
        UserRegisteredDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        Result<UserResponse> result = await getUserHandler.Handle(
            new GetUserQuery(domainEvent.UserId),
            cancellationToken);

        if (result is not UserResponse userResponse)
        {
            throw new AppException(nameof(GetUserQuery), result.Error);
        }

        await eventBus.PublishAsync(
            new UserRegisteredIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                userResponse.Id,
                userResponse.Email,
                userResponse.FirstName,
                userResponse.LastName),
            cancellationToken);
    }
}
