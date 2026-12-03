using System.Diagnostics;
using System.Diagnostics.Metrics;
using System.Reflection;
using FluentValidation;
using FluentValidation.Results;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;

namespace Orbit.Common.Infrastructure.Pipeline;

public static class ApplicationPipelineTelemetry
{
    public const string ActivitySourceName = "Orbit.Common.Application";
    public const string MeterName = "Orbit.Common.Application";

    public static readonly ActivitySource ActivitySource = new(ActivitySourceName);
    public static readonly Meter Meter = new(MeterName);

    public static readonly Counter<long> CommandsExecuted =
        Meter.CreateCounter<long>("orbit.cqrs.commands.executed", description: "Total commands processed.");

    public static readonly Counter<long> CommandsFailed =
        Meter.CreateCounter<long>("orbit.cqrs.commands.failed", description: "Commands that returned domain or validation failure.");

    public static readonly Histogram<double> CommandDurationMs =
        Meter.CreateHistogram<double>("orbit.cqrs.command.duration", unit: "ms", description: "Command execution duration in milliseconds.");
}

internal sealed class ValidationCommandHandlerDecorator<TCommand>(
    ICommandHandler<TCommand> innerHandler,
    IEnumerable<IValidator<TCommand>> validators) : ICommandHandler<TCommand>
    where TCommand : ICommand
{
    public async Task<Result> Handle(TCommand command, CancellationToken cancellationToken = default)
    {
        ValidationFailure[] failures = await ValidationHelper.ValidateAsync(command, validators, cancellationToken);
        if (failures.Length > 0)
        {
            return Result.Failure(ValidationHelper.CreateValidationError(failures));
        }

        return await innerHandler.Handle(command, cancellationToken);
    }
}

internal sealed class ValidationCommandHandlerDecorator<TCommand, TResponse>(
    ICommandHandler<TCommand, TResponse> innerHandler,
    IEnumerable<IValidator<TCommand>> validators) : ICommandHandler<TCommand, TResponse>
    where TCommand : ICommand<TResponse>
    where TResponse : notnull
{
    public async Task<Result<TResponse>> Handle(TCommand command, CancellationToken cancellationToken = default)
    {
        ValidationFailure[] failures = await ValidationHelper.ValidateAsync(command, validators, cancellationToken);
        if (failures.Length > 0)
        {
            return Result.ValidationFailure<TResponse>(ValidationHelper.CreateValidationError(failures));
        }

        return await innerHandler.Handle(command, cancellationToken);
    }
}

internal static class ValidationHelper
{
    public static async Task<ValidationFailure[]> ValidateAsync<TCommand>(
        TCommand command,
        IEnumerable<IValidator<TCommand>> validators,
        CancellationToken cancellationToken)
    {
        IValidator<TCommand>[] validatorArray = validators as IValidator<TCommand>[] ?? validators.ToArray();
        if (validatorArray.Length == 0)
        {
            return [];
        }

        ValidationContext<TCommand> context = new(command);

        ValidationResult[] results = await Task.WhenAll(
            validatorArray.Select(v => v.ValidateAsync(context, cancellationToken)));

        return results
            .Where(r => !r.IsValid)
            .SelectMany(r => r.Errors)
            .ToArray();
    }

    public static ValidationError CreateValidationError(ValidationFailure[] failures) =>
        new(failures.Select(f => Error.Problem(f.ErrorCode, f.ErrorMessage)).ToArray());
}

internal sealed class LoggingCommandHandlerDecorator<TCommand>(
    ICommandHandler<TCommand> innerHandler,
    ILogger<LoggingCommandHandlerDecorator<TCommand>> logger) : ICommandHandler<TCommand>
    where TCommand : ICommand
{
    public async Task<Result> Handle(TCommand command, CancellationToken cancellationToken = default)
    {
        string commandName = typeof(TCommand).Name;
        using Activity? activity = ApplicationPipelineTelemetry.ActivitySource.StartActivity(commandName);
        Stopwatch sw = Stopwatch.StartNew();

        logger.LogInformation("Processing command {CommandName}", commandName);
        Result result = await innerHandler.Handle(command, cancellationToken);
        sw.Stop();

        KeyValuePair<string, object?> tag = new("command", commandName);
        ApplicationPipelineTelemetry.CommandsExecuted.Add(1, tag);
        ApplicationPipelineTelemetry.CommandDurationMs.Record(sw.Elapsed.TotalMilliseconds, tag);

        if (result.IsSuccess)
        {
            logger.LogInformation("Completed command {CommandName}", commandName);
        }
        else
        {
            ApplicationPipelineTelemetry.CommandsFailed.Add(1, tag);
            activity?.SetStatus(ActivityStatusCode.Error, result.Error.Code);
            logger.LogWarning(
                "Completed command {CommandName} with error {ErrorCode}: {ErrorDescription}",
                commandName,
                result.Error.Code,
                result.Error.Description);
        }

        return result;
    }
}

internal sealed class LoggingCommandHandlerDecorator<TCommand, TResponse>(
    ICommandHandler<TCommand, TResponse> innerHandler,
    ILogger<LoggingCommandHandlerDecorator<TCommand, TResponse>> logger) : ICommandHandler<TCommand, TResponse>
    where TCommand : ICommand<TResponse>
    where TResponse : notnull
{
    public async Task<Result<TResponse>> Handle(TCommand command, CancellationToken cancellationToken = default)
    {
        string commandName = typeof(TCommand).Name;
        using Activity? activity = ApplicationPipelineTelemetry.ActivitySource.StartActivity(commandName);
        Stopwatch sw = Stopwatch.StartNew();

        logger.LogInformation("Processing command {CommandName}", commandName);
        Result<TResponse> result = await innerHandler.Handle(command, cancellationToken);
        sw.Stop();

        KeyValuePair<string, object?> tag = new("command", commandName);
        ApplicationPipelineTelemetry.CommandsExecuted.Add(1, tag);
        ApplicationPipelineTelemetry.CommandDurationMs.Record(sw.Elapsed.TotalMilliseconds, tag);

        if (result.IsSuccess)
        {
            logger.LogInformation("Completed command {CommandName}", commandName);
        }
        else
        {
            ApplicationPipelineTelemetry.CommandsFailed.Add(1, tag);
            activity?.SetStatus(ActivityStatusCode.Error, result.Error.Code);
            logger.LogWarning(
                "Completed command {CommandName} with error {ErrorCode}: {ErrorDescription}",
                commandName,
                result.Error.Code,
                result.Error.Description);
        }

        return result;
    }
}

internal sealed class LoggingQueryHandlerDecorator<TQuery, TResponse>(
    IQueryHandler<TQuery, TResponse> innerHandler,
    ILogger<LoggingQueryHandlerDecorator<TQuery, TResponse>> logger) : IQueryHandler<TQuery, TResponse>
    where TQuery : IQuery<TResponse>
    where TResponse : notnull
{
    public async Task<Result<TResponse>> Handle(TQuery query, CancellationToken cancellationToken = default)
    {
        string queryName = typeof(TQuery).Name;
        using Activity? activity = ApplicationPipelineTelemetry.ActivitySource.StartActivity(queryName);

        logger.LogDebug("Processing query {QueryName}", queryName);
        Result<TResponse> result = await innerHandler.Handle(query, cancellationToken);

        if (result.IsFailure)
        {
            activity?.SetStatus(ActivityStatusCode.Error, result.Error.Code);
            logger.LogWarning(
                "Completed query {QueryName} with error {ErrorCode}: {ErrorDescription}",
                queryName,
                result.Error.Code,
                result.Error.Description);
        }

        return result;
    }
}

public static class CqrsRegistrationExtensions
{
    public static IServiceCollection AddModuleApplication(
        this IServiceCollection services,
        Assembly moduleApplicationAssembly)
    {
        services.AddValidatorsFromAssembly(moduleApplicationAssembly, includeInternalTypes: true);

        Type[] concreteTypes = moduleApplicationAssembly
            .GetTypes()
            .Where(t => t is { IsAbstract: false, IsInterface: false })
            .ToArray();

        foreach (Type implementationType in concreteTypes)
        {
            foreach (Type iface in implementationType.GetInterfaces().Where(i => i.IsGenericType))
            {
                Type genericDef = iface.GetGenericTypeDefinition();

                if (genericDef == typeof(ICommandHandler<>))
                {
                    RegisterCommandHandler(services, iface, implementationType);
                }
                else if (genericDef == typeof(ICommandHandler<,>))
                {
                    RegisterCommandWithResponseHandler(services, iface, implementationType);
                }
                else if (genericDef == typeof(IQueryHandler<,>))
                {
                    RegisterQueryHandler(services, iface, implementationType);
                }
                else if (genericDef == typeof(IDomainEventHandler<>))
                {
                    services.AddScoped(implementationType);
                    services.AddScoped(iface, sp => sp.GetRequiredService(implementationType));
                }
            }
        }

        return services;
    }

    private static void RegisterCommandHandler(
        IServiceCollection services,
        Type serviceInterface,
        Type implementationType)
    {
        Type commandType = serviceInterface.GetGenericArguments()[0];
        Type validationType = typeof(ValidationCommandHandlerDecorator<>).MakeGenericType(commandType);
        Type loggingType = typeof(LoggingCommandHandlerDecorator<>).MakeGenericType(commandType);

        services.AddScoped(implementationType);
        services.AddScoped(serviceInterface, sp =>
        {
            object inner = sp.GetRequiredService(implementationType);
            object validated = ActivatorUtilities.CreateInstance(sp, validationType, inner);
            return ActivatorUtilities.CreateInstance(sp, loggingType, validated);
        });
    }

    private static void RegisterCommandWithResponseHandler(
        IServiceCollection services,
        Type serviceInterface,
        Type implementationType)
    {
        Type[] args = serviceInterface.GetGenericArguments();
        Type validationType = typeof(ValidationCommandHandlerDecorator<,>).MakeGenericType(args);
        Type loggingType = typeof(LoggingCommandHandlerDecorator<,>).MakeGenericType(args);

        services.AddScoped(implementationType);
        services.AddScoped(serviceInterface, sp =>
        {
            object inner = sp.GetRequiredService(implementationType);
            object validated = ActivatorUtilities.CreateInstance(sp, validationType, inner);
            return ActivatorUtilities.CreateInstance(sp, loggingType, validated);
        });
    }

    private static void RegisterQueryHandler(
        IServiceCollection services,
        Type serviceInterface,
        Type implementationType)
    {
        Type[] args = serviceInterface.GetGenericArguments();
        Type loggingType = typeof(LoggingQueryHandlerDecorator<,>).MakeGenericType(args);

        services.AddScoped(implementationType);
        services.AddScoped(serviceInterface, sp =>
        {
            object inner = sp.GetRequiredService(implementationType);
            return ActivatorUtilities.CreateInstance(sp, loggingType, inner);
        });
    }
}
