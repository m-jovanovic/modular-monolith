using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Orbit.Common.Application.Authorization;
using Orbit.Common.Infrastructure;
using Orbit.Common.Infrastructure.Pipeline;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Modules.Users.Domain.Abstractions;
using Orbit.Modules.Users.Domain.Users;
using Orbit.Modules.Users.Infrastructure.Authentication;
using Orbit.Modules.Users.Infrastructure.Authorization;
using Orbit.Modules.Users.Infrastructure.Users;

namespace Orbit.Modules.Users.Infrastructure;

public static class UsersModule
{
    public static IServiceCollection AddUsersModule(
        this IServiceCollection services,
        IConfiguration configuration)
    {
        services.AddModuleApplication(Application.AssemblyReference.Assembly);
        services.AddEndpoints(Presentation.AssemblyReference.Assembly);

        services.AddModuleDatabase<UsersDbContext>(
            configuration,
            moduleName: "Users",
            schemaName: Schemas.Users,
            domainAssembly: typeof(User).Assembly);

        services.AddScoped<IUserRepository, UserRepository>();
        services.AddScoped<IUsersUnitOfWork>(sp => sp.GetRequiredService<UsersDbContext>());
        services.AddSingleton<IPasswordHasher, PasswordHasher>();
        services.AddSingleton<IJwtProvider, JwtProvider>();
        services.AddScoped<IPermissionService, PermissionService>();

        return services;
    }
}
