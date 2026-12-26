using System.Diagnostics;
using System.Net.Sockets;
using Npgsql;

namespace ModularMonolith.Common.Database;

public static class DatabaseStartup
{
    /// <summary>
    /// Waits until PostgreSQL accepts connections, because the API and the database can start at the same time. After
    /// <paramref name="limit"/> it throws the last error. A refusal that waiting cannot change (a wrong password, a
    /// database that EF Core has yet to create) ends the wait, and the first query reports it.
    /// </summary>
    public static async Task WaitForConnectionAsync(NpgsqlDataSource dataSource, TimeSpan limit)
    {
        long started = Stopwatch.GetTimestamp();
        while (true)
        {
            try
            {
                await using NpgsqlConnection connection = await dataSource.OpenConnectionAsync();
                return;
            }
            catch (PostgresException exception) when (!exception.IsTransient)
            {
                return;
            }
            catch (Exception exception) when (
                exception is NpgsqlException or SocketException && Stopwatch.GetElapsedTime(started) < limit)
            {
                await Task.Delay(TimeSpan.FromMilliseconds(500));
            }
        }
    }
}
