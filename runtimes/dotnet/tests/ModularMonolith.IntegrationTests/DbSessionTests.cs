using ModularMonolith.Common.Database;
using ModularMonolith.Common.Domain;
using Npgsql;
using Testcontainers.PostgreSql;
using Xunit;

namespace ModularMonolith.IntegrationTests;

/// <summary>Queued writes keep the promises of a transaction: in order, all or nothing, and committed once it returns.</summary>
public sealed class DbSessionTests : IAsyncLifetime
{
    private const string Insert = "INSERT INTO notes (id, body, noted_at_utc) VALUES (@Id, @Body, @NotedAtUtc)";
    private const string Count = "SELECT COUNT(*)::int FROM notes";

    private readonly PostgreSqlContainer _postgres = new PostgreSqlBuilder("postgres:18-alpine")
        .WithCommand("-c", "fsync=off", "-c", "synchronous_commit=off", "-c", "full_page_writes=off")
        .Build();

    private NpgsqlDataSource _dataSource = null!;

    public async Task InitializeAsync()
    {
        await _postgres.StartAsync(Token);
        _dataSource = NpgsqlDataSource.Create(_postgres.GetConnectionString());
        await using DbSession session = new(_dataSource);
        await session.ExecuteAsync(
            """
            CREATE TABLE notes (
                id int PRIMARY KEY, body text NULL, noted_at_utc timestamptz NULL,
                parent int NULL REFERENCES notes (id) DEFERRABLE INITIALLY DEFERRED)
            """,
            null,
            Token);
    }

    public async Task DisposeAsync()
    {
        await _dataSource.DisposeAsync();
        await _postgres.DisposeAsync();
    }

    private static CancellationToken Token => CancellationToken.None;

    [Fact]
    public async Task QueuedWrites_AreVisibleToTheNextStatement_AndCommittedWhenTheTransactionReturns()
    {
        await using DbSession session = new(_dataSource);
        bool notified = false;

        await session.InTransactionAsync(
            async () =>
            {
                session.AfterCommit(() => notified = true);
                await WriteAsync(session, 1, "first", DateTime.UtcNow);
                Assert.Equal(1, await session.ExecuteScalarAsync<int>(Count, null, Token));
                await WriteAsync(session, 2, null, null);
                await session.WriteAsync("UPDATE notes SET body = 'changed' WHERE id = @Id", new { Id = 2 }, Token);
            },
            Token);

        Assert.True(notified);
        Assert.Equal(["first", "changed"], await BodiesAsync());

        // The session and its pooled connection are ready for the next transaction.
        await session.InTransactionAsync(() => WriteAsync(session, 3, "third", null), Token);
        Assert.Equal(["first", "changed", "third"], await BodiesAsync());
    }

    [Fact]
    public async Task AFailingQueuedWrite_RollsEverythingBack_AndLeavesTheSessionUsable()
    {
        await using DbSession session = new(_dataSource);
        bool notified = false;

        PostgresException duplicate = await Assert.ThrowsAsync<PostgresException>(() => session.InTransactionAsync(
            async () =>
            {
                session.AfterCommit(() => notified = true);
                await WriteAsync(session, 1, "first", null);
                await WriteAsync(session, 1, "duplicate", null);
                await WriteAsync(session, 2, "after the failure", null);
            },
            Token));

        Assert.Equal(PostgresErrorCodes.UniqueViolation, duplicate.SqlState);
        Assert.False(notified);
        Assert.Empty(await BodiesAsync());

        await session.InTransactionAsync(() => WriteAsync(session, 1, "retried", null), Token);
        Assert.Equal(["retried"], await BodiesAsync());
    }

    [Fact]
    public async Task ACommitThatFails_ThrowsAndWritesNothing()
    {
        await using DbSession session = new(_dataSource);

        PostgresException violation = await Assert.ThrowsAsync<PostgresException>(() => session.InTransactionAsync(
            () => session.WriteAsync("INSERT INTO notes (id, parent) VALUES (@Id, 99)", new { Id = 1 }, Token),
            Token));

        Assert.Equal(PostgresErrorCodes.ForeignKeyViolation, violation.SqlState);
        Assert.Empty(await BodiesAsync());
    }

    [Fact]
    public async Task AFailedResult_DropsTheQueuedWrites()
    {
        await using DbSession session = new(_dataSource);

        Result result = await session.InTransactionAsync(
            async () =>
            {
                await WriteAsync(session, 1, "never sent", null);
                return Result.Failure(Error.Conflict("Notes.Refused", "Refused."));
            },
            Token);

        Assert.True(result.IsFailure);
        await WriteAsync(session, 2, "outside a transaction, at once", null);
        Assert.Equal(["outside a transaction, at once"], await BodiesAsync());
    }

    private static Task WriteAsync(DbSession session, int id, string? body, DateTime? notedAtUtc) =>
        session.WriteAsync(Insert, new { Id = id, Body = body, NotedAtUtc = notedAtUtc }, Token);

    /// <summary>What another connection sees.</summary>
    private async Task<List<string>> BodiesAsync()
    {
        await using DbSession other = new(_dataSource);
        return await other.QueryAsync<string>("SELECT body FROM notes ORDER BY id", null, Token);
    }
}
