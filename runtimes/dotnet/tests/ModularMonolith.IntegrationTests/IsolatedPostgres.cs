using Npgsql;
using Testcontainers.PostgreSql;

namespace ModularMonolith.IntegrationTests;

/// <summary>
/// Each fixture owns a database. CI may supply a ready PostgreSQL server to avoid starting a container for every
/// fixture. Local runs retain their own container. The supplied account must be able to create and drop databases.
/// </summary>
internal sealed class IsolatedPostgres(bool webFixture = false) : IAsyncDisposable
{
    private readonly string? _adminConnection = Environment.GetEnvironmentVariable("APP_TEST_DOTNET_POSTGRES_ADMIN");
    private PostgreSqlContainer? _container;
    private string? _database;
    private string? _connectionString;

    public async Task StartAsync(CancellationToken cancellationToken = default)
    {
        if (string.IsNullOrWhiteSpace(_adminConnection))
        {
            PostgreSqlBuilder builder = new PostgreSqlBuilder("postgres:18-alpine")
                .WithCommand("-c", "fsync=off", "-c", "synchronous_commit=off", "-c", "full_page_writes=off");
            if (webFixture)
            {
                builder = builder.WithDatabase("modular_monolith_integration_tests")
                    .WithUsername("modular_monolith_test")
                    .WithPassword("modular_monolith_test_pw");
            }

            _container = builder.Build();
            await _container.StartAsync(cancellationToken);
            _connectionString = _container.GetConnectionString();
            return;
        }

        string database = $"integration_{Guid.NewGuid():N}";
        await using NpgsqlConnection admin = new(AdminConnectionString());
        await admin.OpenAsync(cancellationToken);
        await using NpgsqlCommand create = new($"CREATE DATABASE {database}", admin);
        await create.ExecuteNonQueryAsync(cancellationToken);
        _database = database;
        _connectionString = new NpgsqlConnectionStringBuilder(_adminConnection)
        {
            Database = database,
            Pooling = true
        }.ConnectionString;
    }

    public string GetConnectionString() => _connectionString ?? throw new InvalidOperationException("PostgreSQL has not started.");

    public async ValueTask DisposeAsync()
    {
        if (_container is not null)
        {
            await _container.DisposeAsync();
        }

        if (_database is not null)
        {
            await using NpgsqlConnection admin = new(AdminConnectionString());
            await admin.OpenAsync();
            await using NpgsqlCommand drop = new($"DROP DATABASE IF EXISTS {_database} WITH (FORCE)", admin);
            await drop.ExecuteNonQueryAsync();
        }
    }

    private string AdminConnectionString() => new NpgsqlConnectionStringBuilder(_adminConnection!)
    {
        Pooling = false
    }.ConnectionString;
}
