using FluentValidation;
using Microsoft.AspNetCore.Routing;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using ModularMonolith.Common;
using ModularMonolith.Common.Auth;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Outbox;
using ModularMonolith.Modules.Users.Database;
using ModularMonolith.Modules.Users.Domain.Users;
using ModularMonolith.Modules.Users.Features.Authentication;
using ModularMonolith.Modules.Users.Features.Authorization;
using ModularMonolith.Modules.Users.Features.Users;

namespace ModularMonolith.Modules.Users;

public static class UsersModule
{
    public static IServiceCollection AddUsersModule(
        this IServiceCollection services,
        IConfiguration configuration)
    {
        services.AddScoped<UsersDb>();
        services.AddScoped<ChangeUserRoleCommandHandler>();
        services.AddScoped<ChangeUserStatusCommandHandler>();
        services.AddScoped<CreateFirstAdminCommandHandler>();
        services.AddScoped<GetUserPermissionsQueryHandler>();
        services.AddScoped<GetUserQueryHandler>();
        services.AddScoped<GetUsersQueryHandler>();
        services.AddScoped<LoginUserCommandHandler>();
        services.AddScoped<ProvisionExternalUserCommandHandler>();
        services.AddScoped<RegisterUserCommandHandler>();
        services.AddScoped<UpdateUserProfileCommandHandler>();

        services.AddSingleton<IValidator<ChangeUserRoleCommand>, ChangeUserRoleCommandValidator>();
        services.AddSingleton<IValidator<ChangeUserStatusCommand>, ChangeUserStatusCommandValidator>();
        services.AddSingleton<IValidator<LoginUserCommand>, LoginUserCommandValidator>();
        services.AddSingleton<IValidator<ProvisionExternalUserCommand>, ProvisionExternalUserCommandValidator>();
        services.AddSingleton<IValidator<RegisterUserCommand>, RegisterUserCommandValidator>();
        services.AddSingleton<IValidator<UpdateUserProfileCommand>, UpdateUserProfileCommandValidator>();

        services.AddScoped<IDomainEventHandler<UserProfileUpdatedDomainEvent>, UserProfileUpdatedDomainEventHandler>();
        services.AddScoped<IDomainEventHandler<UserRegisteredDomainEvent>, UserRegisteredDomainEventHandler>();

        services.AddModuleDatabase<UsersDbContext>(moduleName: "Users", schemaName: Schemas.Users);

        services.AddSingleton<JwtProvider>();
        services.AddScoped<IPermissionService, PermissionService>();

        return services;
    }

    public static IEndpointRouteBuilder MapUsersEndpoints(this IEndpointRouteBuilder app)
    {
        LoginUserEndpoint.MapEndpoint(app);
        RegisterUserEndpoint.MapEndpoint(app);
        ChangeUserRoleEndpoint.MapEndpoint(app);
        ChangeUserStatusEndpoint.MapEndpoint(app);
        GetCurrentUserEndpoint.MapEndpoint(app);
        GetUsersEndpoint.MapEndpoint(app);
        UpdateUserProfileEndpoint.MapEndpoint(app);

        return app;
    }

    public static async Task SeedDemoUsersAsync(this IServiceProvider services, IEnumerable<DemoUser> users)
    {
        RegisterUserCommandHandler registerUser = services.GetRequiredService<RegisterUserCommandHandler>();

        foreach (DemoUser user in users)
        {
            Role role = Role.FromName(user.Role)
                ?? throw new InvalidOperationException($"Unknown demo role '{user.Role}'.");
            await registerUser.Handle(
                new RegisterUserCommand(user.Email, user.Password, user.FirstName, user.LastName),
                role,
                CancellationToken.None);
        }
    }

    /// <summary>
    /// Gives the configured account the Admin role while there is no administrator. A refusal is logged and does not
    /// stop the host, which would otherwise be unreachable over one setting.
    /// </summary>
    public static async Task EnsureFirstAdminAsync(
        this IServiceProvider services,
        string email,
        string password,
        ILogger logger)
    {
        Result<bool> result = await services.GetRequiredService<CreateFirstAdminCommandHandler>()
            .Handle(new CreateFirstAdminCommand(email, password));

        if (result.IsFailure)
        {
            // Codes only for a validation failure: its messages describe the rejected values.
            logger.LogError(
                "The first administrator was not created: {Reason}",
                result.Error is ValidationError validation
                    ? string.Join(", ", validation.Errors.Select(e => e.Code))
                    : result.Error.Description);
        }
        else if (result.ValueOrThrow)
        {
            logger.LogInformation(
                "Created the first administrator. FirstAdmin__Password can now be removed from the configuration.");
        }
    }
}

public sealed record DemoUser(string Email, string Password, string FirstName, string LastName, string Role);
