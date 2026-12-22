using Dapper;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Options;
using ModularMonolith.Common.Domain;
using Npgsql;

namespace ModularMonolith.Common.Outbox;

/// <summary>
/// An unprocessed outbox message whose last dispatch failed. A parked one used up its attempts and stays until
/// someone retries it.
/// </summary>
public sealed record FailedOutboxMessage(
    Guid Id,
    string Module,
    string Type,
    DateTime OccurredOnUtc,
    int Attempts,
    bool IsParked,
    DateTime? NextAttemptOnUtc,
    string Error);

/// <summary>Lists and retries the failed outbox messages of every module, for the system endpoints.</summary>
public sealed class OutboxRecovery(
    IEnumerable<RegisteredModuleSchema> modules,
    NpgsqlDataSource dataSource,
    IOptions<OutboxOptions> options,
    IServiceProvider services)
{
    private const int MaxListed = 100;
    private readonly int _maxAttempts = options.Value.MaxAttempts;

    /// <summary>Parked messages first, then newest first.</summary>
    public async Task<IReadOnlyCollection<FailedOutboxMessage>> ListFailedAsync(CancellationToken cancellationToken = default)
    {
        await using NpgsqlConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);
        List<FailedOutboxMessage> failed = [];
        foreach (RegisteredModuleSchema module in modules)
        {
            IEnumerable<OutboxMessage> messages = await connection.QueryAsync<OutboxMessage>(new CommandDefinition(
                ModuleSql.ListFailedOutbox(module.SchemaName, MaxListed),
                new { MaxAttempts = _maxAttempts },
                cancellationToken: cancellationToken));
            failed.AddRange(messages.Select(message => ToFailedMessage(module.ModuleName, message)));
        }

        return failed
            .OrderByDescending(m => m.IsParked)
            .ThenByDescending(m => m.OccurredOnUtc)
            .ThenByDescending(m => m.Id)
            .Take(MaxListed)
            .ToArray();
    }

    /// <summary>
    /// Makes a failed message of the named module due now and wakes that module's outbox. The module name is
    /// case-insensitive.
    /// </summary>
    public async Task<Result> RetryAsync(string moduleName, Guid id, CancellationToken cancellationToken = default)
    {
        RegisteredModuleSchema? module = modules.FirstOrDefault(m =>
            string.Equals(m.ModuleName, moduleName, StringComparison.OrdinalIgnoreCase));
        if (module is null)
        {
            return Error.NotFound("General.NotFound", "There is no module with this name.");
        }

        await using NpgsqlConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);
        int updated = await connection.ExecuteAsync(new CommandDefinition(
            ModuleSql.RetryOutboxMessage(module.SchemaName),
            new { Id = id, MaxAttempts = _maxAttempts },
            cancellationToken: cancellationToken));
        if (updated == 0)
        {
            return Error.NotFound("General.NotFound", "The module has no failed outbox message with this id.");
        }

        Type signalType = typeof(OutboxWakeupSignal<>).MakeGenericType(module.DbContextType);
        ((OutboxWakeupSignal)services.GetRequiredService(signalType)).Pulse();
        return Result.Success();
    }

    private FailedOutboxMessage ToFailedMessage(string moduleName, OutboxMessage message)
    {
        bool isParked = message.AttemptCount >= _maxAttempts;
        return new FailedOutboxMessage(
            message.Id,
            moduleName,
            message.Type,
            message.OccurredOnUtc,
            message.AttemptCount,
            isParked,
            isParked ? null : message.NextAttemptOnUtc,
            message.Error ?? string.Empty);
    }
}
