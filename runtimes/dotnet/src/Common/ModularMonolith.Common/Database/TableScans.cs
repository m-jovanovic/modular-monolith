namespace ModularMonolith.Common.Database;

/// <summary>
/// Lets two searches that read a whole table run at the same time. The scan is parallel, so two of them already use
/// most of a database server's processors, and more would only slow down everything else.
/// </summary>
public static class TableScans
{
    private static readonly SemaphoreSlim Places = new(2);

    /// <summary>
    /// Waits for a place, which the caller disposes after the scan. Open the connection after this, or waiting
    /// searches would empty the pool.
    /// </summary>
    public static async Task<Place> StartAsync(CancellationToken cancellationToken)
    {
        await Places.WaitAsync(cancellationToken);
        return new Place();
    }

    public sealed class Place : IDisposable
    {
        public void Dispose() => Places.Release();
    }
}
