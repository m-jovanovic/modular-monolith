using System.IdentityModel.Tokens.Jwt;
using System.Reflection;
using Microsoft.AspNetCore.Authentication;
using Microsoft.AspNetCore.Authentication.JwtBearer;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Diagnostics;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Migrations;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.DependencyInjection.Extensions;
using Microsoft.Extensions.Logging;
using Microsoft.IdentityModel.Tokens;
using Npgsql;
using OpenTelemetry.Logs;
using OpenTelemetry.Metrics;
using OpenTelemetry.Resources;
using OpenTelemetry.Trace;
using Orbit.Common.Application.Caching;
using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.EventBus;
using Orbit.Common.EventBus;
using Orbit.Common.Infrastructure.Authentication;
using Orbit.Common.Infrastructure.Authorization;
using Orbit.Common.Infrastructure.Caching;
using Orbit.Common.Infrastructure.Clock;
using Orbit.Common.Infrastructure.Data;
using Orbit.Common.Infrastructure.Inbox;
using Orbit.Common.Infrastructure.Outbox;
using Orbit.Common.Infrastructure.Pipeline;

namespace Orbit.Common.Infrastructure;

public sealed class GlobalExceptionHandler(ILogger<GlobalExceptionHandler> logger) : IExceptionHandler
{
    public async ValueTask<bool> TryHandleAsync(
        HttpContext httpContext,
        Exception exception,
        CancellationToken cancellationToken)
    {
        logger.LogError(
            exception,
            "Unhandled exception occurred on {Method} {Path}",
            httpContext.Request.Method,
            httpContext.Request.Path);

        ProblemDetails problemDetails = new()
        {
            Status = StatusCodes.Status500InternalServerError,
            Type = "https://datatracker.ietf.org/doc/html/rfc9110#section-15.6.1",
            Title = "Server failure",
            Detail = "An unexpected error occurred while processing your request."
        };

        httpContext.Response.StatusCode = problemDetails.Status.Value;
        await httpContext.Response.WriteAsJsonAsync(problemDetails, cancellationToken);
        return true;
    }
}

public static class InfrastructureConfiguration
{
    public static ILoggingBuilder AddOrbitOpenTelemetryLogging(
        this ILoggingBuilder logging,
        IConfiguration configuration,
        string serviceName)
    {
        logging.AddOpenTelemetry(options =>
        {
            options.SetResourceBuilder(ResourceBuilder.CreateDefault().AddService(serviceName));
            options.IncludeFormattedMessage = true;
            options.IncludeScopes = true;
            options.ParseStateValues = true;

            string? otlpEndpoint = configuration["OTEL_EXPORTER_OTLP_ENDPOINT"];
            if (!string.IsNullOrWhiteSpace(otlpEndpoint))
            {
                options.AddOtlpExporter(exporter => exporter.Endpoint = new Uri(otlpEndpoint));
            }
        });

        return logging;
    }

    public static IServiceCollection AddCommonInfrastructure(
        this IServiceCollection services,
        IConfiguration configuration,
        string serviceName)
    {
        JwtSecurityTokenHandler.DefaultInboundClaimTypeMap.Clear();

        services.TryAddSingleton<IDateTimeProvider, DateTimeProvider>();
        services.AddMemoryCache();
        services.TryAddSingleton<ICacheService, CacheService>();

        services.TryAddSingleton(sp =>
        {
            IConfiguration resolvedConfig = sp.GetRequiredService<IConfiguration>();
            string databaseConnectionString = resolvedConfig.GetConnectionString("Database")
                ?? throw new InvalidOperationException("Connection string 'Database' is not configured.");
            return new NpgsqlDataSourceBuilder(databaseConnectionString).Build();
        });
        services.TryAddSingleton<IDbConnectionFactory, DbConnectionFactory>();

        services.TryAddSingleton<ModuleSchemaRegistry>();
        services.TryAddSingleton<OutboxSerializerRegistry>();
        services.TryAddSingleton<OutboxActivityTracker>();

        services.AddChannelEventBus(configuration);

        ConfigureAuthenticationAndAuthorization(services, configuration);

        services.AddHealthChecks();

        ConfigureOpenTelemetry(services, configuration, serviceName);

        return services;
    }

    private static void ConfigureAuthenticationAndAuthorization(
        IServiceCollection services,
        IConfiguration configuration)
    {
        services.Configure<AuthenticationSettings>(configuration.GetSection(AuthenticationSettings.SectionName));
        services.Configure<JwtOptions>(configuration.GetSection(JwtOptions.SectionName));

        AuthenticationSettings authSettings = configuration
            .GetSection(AuthenticationSettings.SectionName)
            .Get<AuthenticationSettings>() ?? new AuthenticationSettings();

        if (!authSettings.IsOidcMode && !string.Equals(authSettings.Mode, AuthenticationModes.LocalJwt, StringComparison.OrdinalIgnoreCase))
        {
            throw new InvalidOperationException("Authentication:Mode must be LocalJwt or Oidc.");
        }

        if (authSettings.IsOidcMode && string.IsNullOrWhiteSpace(authSettings.Oidc.Audience))
        {
            throw new InvalidOperationException("Authentication:Oidc:Audience is required in OIDC mode.");
        }

        services
            .AddAuthentication(JwtBearerDefaults.AuthenticationScheme)
            .AddJwtBearer(options =>
            {
                options.MapInboundClaims = false;

                if (authSettings.IsOidcMode)
                {
                    if (string.IsNullOrWhiteSpace(authSettings.Oidc.Authority))
                    {
                        throw new InvalidOperationException(
                            "Authentication:Oidc:Authority must be configured when Authentication:Mode is 'Oidc'.");
                    }

                    options.Authority = authSettings.Oidc.Authority;
                    options.Audience = authSettings.Oidc.Audience;
                    options.RequireHttpsMetadata = authSettings.Oidc.RequireHttpsMetadata;

                    if (!string.IsNullOrWhiteSpace(authSettings.Oidc.MetadataAddress))
                    {
                        options.MetadataAddress = authSettings.Oidc.MetadataAddress;
                    }

                    options.TokenValidationParameters = new TokenValidationParameters
                    {
                        ValidateAudience = true,
                        ValidAudience = authSettings.Oidc.Audience,
                        ValidateIssuer = true,
                        ValidIssuers = authSettings.Oidc.ValidIssuers.Length > 0
                            ? authSettings.Oidc.ValidIssuers
                            : null,
                        ValidateIssuerSigningKey = true,
                        ValidAlgorithms =
                        [
                            SecurityAlgorithms.RsaSha256,
                            SecurityAlgorithms.RsaSha384,
                            SecurityAlgorithms.RsaSha512,
                            SecurityAlgorithms.RsaSsaPssSha256,
                            SecurityAlgorithms.RsaSsaPssSha384,
                            SecurityAlgorithms.RsaSsaPssSha512,
                            SecurityAlgorithms.EcdsaSha256,
                            SecurityAlgorithms.EcdsaSha384,
                            SecurityAlgorithms.EcdsaSha512
                        ],
                        RequireSignedTokens = true,
                        RequireExpirationTime = true,
                        ValidateLifetime = true,
                        ClockSkew = TimeSpan.FromSeconds(30)
                    };
                }
                else
                {
                    JwtOptions jwtOptions = configuration
                        .GetSection(JwtOptions.SectionName)
                        .Get<JwtOptions>() ?? new JwtOptions();

                    string? envName = configuration["ASPNETCORE_ENVIRONMENT"]
                        ?? configuration["DOTNET_ENVIRONMENT"]
                        ?? Environment.GetEnvironmentVariable("ASPNETCORE_ENVIRONMENT")
                        ?? Environment.GetEnvironmentVariable("DOTNET_ENVIRONMENT");
                    bool isDevelopment = string.Equals(envName, "Development", StringComparison.OrdinalIgnoreCase);

                    byte[] signingKeyBytes = JwtSecretValidator.ValidateLocalJwtSecret(
                        jwtOptions.SecretKey,
                        isDevelopment);

                    options.TokenValidationParameters = new TokenValidationParameters
                    {
                        ValidateIssuer = true,
                        ValidIssuer = jwtOptions.Issuer,
                        ValidateAudience = true,
                        ValidAudience = jwtOptions.Audience,
                        ValidateIssuerSigningKey = true,
                        IssuerSigningKey = new SymmetricSecurityKey(signingKeyBytes),
                        ValidAlgorithms = [SecurityAlgorithms.HmacSha512],
                        RequireSignedTokens = true,
                        RequireExpirationTime = true,
                        ValidateLifetime = true,
                        ClockSkew = TimeSpan.FromSeconds(30)
                    };
                }
            });

        services.AddAuthorization();
        services.AddTransient<IClaimsTransformation, CustomClaimsTransformation>();
        services.AddTransient<IAuthorizationHandler, PermissionAuthorizationHandler>();
        services.AddSingleton<IAuthorizationPolicyProvider, PermissionAuthorizationPolicyProvider>();
    }

    private static void ConfigureOpenTelemetry(
        IServiceCollection services,
        IConfiguration configuration,
        string serviceName)
    {
        string? otlpEndpoint = configuration["OTEL_EXPORTER_OTLP_ENDPOINT"];

        services
            .AddOpenTelemetry()
            .ConfigureResource(resource => resource.AddService(serviceName))
            .WithTracing(tracing =>
            {
                tracing
                    .AddAspNetCoreInstrumentation()
                    .AddHttpClientInstrumentation()
                    .AddSource("Npgsql")
                    .AddSource(ApplicationPipelineTelemetry.ActivitySourceName)
                    .AddSource(OutboxTelemetry.ActivitySourceName)
                    .AddSource("Orbit.Common.EventBus")
                    .AddSource(InboxTelemetry.ActivitySourceName);

                if (!string.IsNullOrWhiteSpace(otlpEndpoint))
                {
                    tracing.AddOtlpExporter(exporter => exporter.Endpoint = new Uri(otlpEndpoint));
                }
            })
            .WithMetrics(metrics =>
            {
                metrics
                    .AddAspNetCoreInstrumentation()
                    .AddHttpClientInstrumentation()
                    .AddRuntimeInstrumentation()
                    .AddMeter("Npgsql")
                    .AddMeter(ApplicationPipelineTelemetry.MeterName)
                    .AddMeter(OutboxTelemetry.MeterName)
                    .AddMeter("Orbit.Common.EventBus");

                if (!string.IsNullOrWhiteSpace(otlpEndpoint))
                {
                    metrics.AddOtlpExporter(exporter => exporter.Endpoint = new Uri(otlpEndpoint));
                }
            });
    }

    public static IServiceCollection AddModuleDatabase<TDbContext>(
        this IServiceCollection services,
        IConfiguration configuration,
        string moduleName,
        string schemaName,
        Assembly domainAssembly)
        where TDbContext : DbContext
    {
        _ = configuration;

        services.AddSingleton(new RegisteredModuleSchema(
            moduleName,
            schemaName,
            typeof(TDbContext),
            domainAssembly));
        services.AddSingleton<OutboxWakeupSignal<TDbContext>>();
        services.AddScoped<InsertOutboxMessagesInterceptor<TDbContext>>();

        services.AddDbContext<TDbContext>((sp, options) =>
        {
            string connectionString = sp.GetRequiredService<IConfiguration>().GetConnectionString("Database")
                ?? throw new InvalidOperationException("Connection string 'Database' is not configured.");

            options
                .UseNpgsql(
                    connectionString,
                    npgsqlOptions => npgsqlOptions.MigrationsHistoryTable(
                        HistoryRepository.DefaultTableName,
                        schemaName))
                .UseSnakeCaseNamingConvention()
                .AddInterceptors(sp.GetRequiredService<InsertOutboxMessagesInterceptor<TDbContext>>());
        });

        services.AddHostedService<ModuleOutboxProcessor<TDbContext>>();

        services
            .AddHealthChecks()
            .AddDbContextCheck<TDbContext>(
                name: $"schema:{schemaName}",
                tags: ["ready", "database", moduleName.ToLowerInvariant()]);

        return services;
    }

    public static IServiceCollection AddIdempotentIntegrationEventHandler<TIntegrationEvent, THandler, TDbContext>(
        this IServiceCollection services,
        string subscriptionName)
        where TIntegrationEvent : class, IIntegrationEvent
        where THandler : class, IIntegrationEventHandler<TIntegrationEvent>
        where TDbContext : DbContext
    {
        services.AddScoped<THandler>();
        services.AddScoped(sp => new IdempotentIntegrationEventHandler<TIntegrationEvent, THandler, TDbContext>(
            sp.GetRequiredService<THandler>(), sp.GetRequiredService<TDbContext>(), subscriptionName));
        services.AddSingleton<IEventBusSubscriptionConfigurator>(
            new SubscriptionConfigurator<
                TIntegrationEvent,
                IdempotentIntegrationEventHandler<TIntegrationEvent, THandler, TDbContext>>(subscriptionName));

        return services;
    }

    private sealed class SubscriptionConfigurator<TIntegrationEvent, TDecoratedHandler>(string subscriptionName)
        : IEventBusSubscriptionConfigurator
        where TIntegrationEvent : class, IIntegrationEvent
        where TDecoratedHandler : class, IIntegrationEventHandler<TIntegrationEvent>
    {
        public void Configure(ISubscriptionRegistrar registrar) =>
            registrar.Subscribe<TIntegrationEvent, TDecoratedHandler>(subscriptionName);
    }
}
