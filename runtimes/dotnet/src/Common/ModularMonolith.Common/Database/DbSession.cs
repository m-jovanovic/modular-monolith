using Dapper;
using ModularMonolith.Common.Domain;
using Npgsql;

namespace ModularMonolith.Common.Database;

/// <summary>
/// One pooled Npgsql connection, and at most one transaction, per DI scope (an HTTP request, an outbox batch or an
/// integration event delivery). Write handlers run their hand-written SQL through it, so everything a use case
/// writes, including its outbox rows, commits or rolls back together, as with pgx, sqlx and JdbcTemplate in the
/// other runtimes. Nested <see cref="InTransactionAsync(Func{Task{Result}}, CancellationToken)"/> calls join the
/// outer transaction.
/// </summary>
public sealed class DbSession(NpgsqlDataSource dataSource) : IAsyncDisposable, IDisposable
{
    private NpgsqlConnection? _connection;
    private NpgsqlTransaction? _transaction;
    private List<Action>? _afterCommit;
    private List<NpgsqlBatchCommand>? _queuedWrites;

    public NpgsqlTransaction? Transaction => _transaction;

    public async ValueTask<NpgsqlConnection> GetConnectionAsync(CancellationToken cancellationToken)
    {
        _connection ??= await dataSource.OpenConnectionAsync(cancellationToken);
        return _connection;
    }

    /// <summary>
    /// Hands the connection back to the pool; the next statement takes one again. Call it before work that needs
    /// no database and takes long (hashing a password), so a pooled connection is not held idle meanwhile.
    /// </summary>
    public async ValueTask ReleaseConnectionAsync()
    {
        if (_transaction is not null)
        {
            throw new InvalidOperationException("The connection cannot be released inside a transaction.");
        }

        if (_connection is not null)
        {
            await _connection.DisposeAsync();
            _connection = null;
        }
    }

    /// <summary>Runs <paramref name="work"/> in a transaction that commits only when it returns a success.</summary>
    public Task<Result> InTransactionAsync(Func<Task<Result>> work, CancellationToken cancellationToken) =>
        RunInTransactionAsync(work, result => result.IsSuccess, cancellationToken);

    /// <inheritdoc cref="InTransactionAsync(Func{Task{Result}}, CancellationToken)"/>
    public Task<Result<T>> InTransactionAsync<T>(Func<Task<Result<T>>> work, CancellationToken cancellationToken)
        where T : notnull =>
        RunInTransactionAsync(work, result => result.IsSuccess, cancellationToken);

    /// <summary>Runs <paramref name="work"/> in a transaction that commits unless it throws.</summary>
    public async Task InTransactionAsync(Func<Task> work, CancellationToken cancellationToken) =>
        await RunInTransactionAsync(
            async () =>
            {
                await work();
                return true;
            },
            _ => true,
            cancellationToken);

    /// <summary>Runs <paramref name="action"/> once the current transaction commits, or now when there is none.</summary>
    public void AfterCommit(Action action)
    {
        if (_transaction is null)
        {
            action();
            return;
        }

        (_afterCommit ??= []).Add(action);
    }

    /// <summary>
    /// Queues a write whose outcome the use case does not look at. The queued writes go out in order and in one
    /// round trip, before the next statement or the commit, so row locks are held for one round trip instead of one
    /// per write. A write that fails throws there and rolls the transaction back. Outside a transaction the write
    /// runs at once.
    /// </summary>
    public Task WriteAsync(string sql, object parameters, CancellationToken cancellationToken)
    {
        if (_transaction is null)
        {
            return ExecuteAsync(sql, parameters, cancellationToken);
        }

        (_queuedWrites ??= []).Add(SqlParameters.Command(sql, parameters));
        return Task.CompletedTask;
    }

    /// <summary>
    /// Runs <paramref name="lockSql"/> and then <paramref name="sql"/> in one round trip and returns the row of the
    /// second. They stay two statements: a statement sees only what was committed when it started, and the second
    /// starts once the lock is granted.
    /// </summary>
    public async Task<T> LockAndQueryAsync<T>(string lockSql, string sql, object parameters, CancellationToken cancellationToken)
    {
        await using SqlMapper.GridReader results = await QueryAfterLockAsync(lockSql, sql, parameters, cancellationToken);
        return await results.ReadSingleAsync<T>();
    }

    /// <summary>
    /// Like <see cref="LockAndQueryAsync{T}"/>, with the rows of <paramref name="rowsSql"/> read in the same round trip.
    /// </summary>
    public async Task<(T State, List<TRow> Rows)> LockAndQueryAsync<T, TRow>(
        string lockSql,
        string sql,
        string rowsSql,
        object parameters,
        CancellationToken cancellationToken)
    {
        await using SqlMapper.GridReader results =
            await QueryAfterLockAsync(lockSql, $"{sql};\n{rowsSql}", parameters, cancellationToken);
        T state = await results.ReadSingleAsync<T>();
        return (state, (await results.ReadAsync<TRow>()).AsList());
    }

    /// <summary>
    /// Like <see cref="LockAndQueryAsync{T, TRow}"/>, when <paramref name="sql"/> returns any number of rows too.
    /// </summary>
    public async Task<(List<T> States, List<TRow> Rows)> LockAndQueryManyAsync<T, TRow>(
        string lockSql,
        string sql,
        string rowsSql,
        object parameters,
        CancellationToken cancellationToken)
    {
        await using SqlMapper.GridReader results =
            await QueryAfterLockAsync(lockSql, $"{sql};\n{rowsSql}", parameters, cancellationToken);
        List<T> states = (await results.ReadAsync<T>()).AsList();
        return (states, (await results.ReadAsync<TRow>()).AsList());
    }

    public async Task<int> ExecuteAsync(string sql, object? parameters, CancellationToken cancellationToken)
    {
        NpgsqlConnection connection = await GetReadyConnectionAsync(cancellationToken);
        return await connection.ExecuteAsync(Command(sql, parameters, cancellationToken));
    }

    public async Task<T?> ExecuteScalarAsync<T>(string sql, object? parameters, CancellationToken cancellationToken)
    {
        NpgsqlConnection connection = await GetReadyConnectionAsync(cancellationToken);
        return await connection.ExecuteScalarAsync<T>(Command(sql, parameters, cancellationToken));
    }

    public async Task<T?> QuerySingleOrDefaultAsync<T>(string sql, object? parameters, CancellationToken cancellationToken)
    {
        NpgsqlConnection connection = await GetReadyConnectionAsync(cancellationToken);
        return await connection.QuerySingleOrDefaultAsync<T>(Command(sql, parameters, cancellationToken));
    }

    public async Task<List<T>> QueryAsync<T>(string sql, object? parameters, CancellationToken cancellationToken)
    {
        NpgsqlConnection connection = await GetReadyConnectionAsync(cancellationToken);
        return (await connection.QueryAsync<T>(Command(sql, parameters, cancellationToken))).AsList();
    }

    public async ValueTask DisposeAsync()
    {
        if (_transaction is not null)
        {
            await _transaction.DisposeAsync();
            _transaction = null;
        }

        if (_connection is not null)
        {
            await _connection.DisposeAsync();
            _connection = null;
        }
    }

    public void Dispose()
    {
        _transaction?.Dispose();
        _transaction = null;
        _connection?.Dispose();
        _connection = null;
    }

    private CommandDefinition Command(string sql, object? parameters, CancellationToken cancellationToken) =>
        new(sql, parameters, _transaction, cancellationToken: cancellationToken);

    private async Task<SqlMapper.GridReader> QueryAfterLockAsync(
        string lockSql,
        string sql,
        object parameters,
        CancellationToken cancellationToken)
    {
        NpgsqlConnection connection = await GetReadyConnectionAsync(cancellationToken);
        SqlMapper.GridReader results =
            await connection.QueryMultipleAsync(Command($"{lockSql};\n{sql}", parameters, cancellationToken));
        await results.ReadAsync();
        return results;
    }

    /// <summary>The connection, with every queued write sent.</summary>
    private async ValueTask<NpgsqlConnection> GetReadyConnectionAsync(CancellationToken cancellationToken)
    {
        NpgsqlConnection connection = await GetConnectionAsync(cancellationToken);
        if (_queuedWrites is { Count: > 0 })
        {
            await SendQueuedWritesAsync(connection, cancellationToken);
        }

        return connection;
    }

    /// <summary>
    /// Commits, together with the writes that are still queued when there are any: the COMMIT is the last statement
    /// of their batch, so it does not cost a round trip of its own. PostgreSQL skips the rest of a batch after a
    /// statement that fails, the COMMIT included, and the transaction is then rolled back as usual.
    /// </summary>
    private async Task CommitAsync(NpgsqlTransaction transaction, CancellationToken cancellationToken)
    {
        if (_queuedWrites is { Count: > 0 })
        {
            _queuedWrites.Add(new NpgsqlBatchCommand("COMMIT"));
            await SendQueuedWritesAsync(await GetConnectionAsync(cancellationToken), cancellationToken);
        }
        else
        {
            await transaction.CommitAsync(cancellationToken);
        }
    }

    private async Task SendQueuedWritesAsync(NpgsqlConnection connection, CancellationToken cancellationToken)
    {
        await using NpgsqlBatch batch = new(connection, _transaction);
        foreach (NpgsqlBatchCommand write in _queuedWrites!)
        {
            batch.BatchCommands.Add(write);
        }

        _queuedWrites.Clear();
        await batch.ExecuteNonQueryAsync(cancellationToken);
    }

    private async Task<T> RunInTransactionAsync<T>(Func<Task<T>> work, Func<T, bool> shouldCommit, CancellationToken cancellationToken)
    {
        if (_transaction is not null)
        {
            return await work();
        }

        NpgsqlConnection connection = await GetConnectionAsync(cancellationToken);
        _transaction = await connection.BeginTransactionAsync(cancellationToken);
        try
        {
            T result = await work();
            if (shouldCommit(result))
            {
                await CommitAsync(_transaction, cancellationToken);
                RunAfterCommit();
            }
            else
            {
                await _transaction.RollbackAsync(cancellationToken);
            }

            return result;
        }
        finally
        {
            _afterCommit?.Clear();
            _queuedWrites?.Clear();
            await _transaction.DisposeAsync();
            _transaction = null;
        }
    }

    private void RunAfterCommit()
    {
        if (_afterCommit is null)
        {
            return;
        }

        foreach (Action action in _afterCommit)
        {
            action();
        }
    }
}
