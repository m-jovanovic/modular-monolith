using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Options;
using ModularMonolith.Common;
using ModularMonolith.Common.Outbox;
using Npgsql;
using Xunit;

namespace ModularMonolith.UnitTests.Common;

public sealed class OutboxWorkerCountTests
{
    private static readonly string[] Schemas = ["users", "catalog", "inventory", "orders", "shipments"];

    [Theory]
    [InlineData("MaxPoolSize=11", 11, 256)]
    [InlineData("Maximum Pool Size=25;Max Auto Prepare=0", 25, 0)]
    [InlineData("Minimum Pool Size=4", 64, 256)]
    [InlineData("Application Name=Test Pool Size", 64, 256)]
    public void DataSource_RespectsExplicitPoolAndPreparationSettings(string settings, int poolSize, int maxAutoPrepare)
    {
        IConfiguration configuration = new ConfigurationBuilder()
            .AddInMemoryCollection(new Dictionary<string, string?>
            {
                ["ConnectionStrings:Database"] = $"Host=localhost;{settings}",
                ["Jwt:SecretKey"] = new('k', 64)
            })
            .Build();
        ServiceCollection services = new();
        services.AddSingleton(configuration);
        services.AddCommonInfrastructure(configuration, "pool-tests", isDevelopment: false);
        using ServiceProvider provider = services.BuildServiceProvider();
        NpgsqlConnectionStringBuilder actual = new(provider.GetRequiredService<NpgsqlDataSource>().ConnectionString);

        Assert.Equal(poolSize, actual.MaxPoolSize);
        Assert.Equal(maxAutoPrepare, actual.MaxAutoPrepare);
    }

    [Theory]
    // configured, pool limit, modules -> effective
    [InlineData(4, 64, 5, 4)]
    [InlineData(8, 64, 5, 6)]
    [InlineData(6, 64, 5, 6)]
    [InlineData(4, 10, 5, 1)]
    [InlineData(4, 20, 5, 2)]
    [InlineData(4, 39, 5, 3)]
    [InlineData(4, 100, 5, 4)]
    [InlineData(16, 100, 5, 10)]
    [InlineData(4, 3, 5, 1)]
    [InlineData(1, 64, 5, 1)]
    [InlineData(0, 64, 5, 1)]
    [InlineData(-3, 64, 5, 1)]
    [InlineData(4, 64, 1, 4)]
    [InlineData(4, 64, 0, 4)]
    public void Effective_CapsConfiguredWorkersAtHalfThePoolPerModule(int configured, int poolMax, int moduleCount, int expected) =>
        Assert.Equal(expected, OutboxWorkerCount.Effective(configured, poolMax, moduleCount));

    [Theory]
    [InlineData(4, 64, 4, false)]
    [InlineData(4, 16, 1, true)]
    [InlineData(0, 64, 1, true)]
    public void WorkerCount_ReadsThePoolLimitOfTheDataSource_AndLogsOnlyWhenItChangesTheConfiguredNumber(
        int configured,
        int poolMax,
        int expected,
        bool expectLogged)
    {
        using NpgsqlDataSource dataSource = NpgsqlDataSource.Create($"Host=localhost;Maximum Pool Size={poolMax}");
        RegisteredModuleSchema[] modules = [.. Schemas.Select(schema => new RegisteredModuleSchema(schema, schema, typeof(DbContext)))];
        RecordingLogger logger = new();

        OutboxWorkerCount workerCount = new(dataSource, modules, Options.Create(new OutboxOptions { Workers = configured }), logger);

        Assert.Equal(expected, workerCount.Value);
        Assert.Equal(expectLogged ? 1 : 0, logger.Messages.Count);
        if (expectLogged)
        {
            Assert.Contains($"{expected} worker(s) per module instead of the configured {configured}", logger.Messages[0], StringComparison.Ordinal);
        }
    }

    private sealed class RecordingLogger : ILogger<OutboxWorkerCount>
    {
        public List<string> Messages { get; } = [];

        public IDisposable? BeginScope<TState>(TState state)
            where TState : notnull => null;

        public bool IsEnabled(LogLevel logLevel) => true;

        public void Log<TState>(
            LogLevel logLevel,
            EventId eventId,
            TState state,
            Exception? exception,
            Func<TState, Exception?, string> formatter) => Messages.Add(formatter(state, exception));
    }
}
