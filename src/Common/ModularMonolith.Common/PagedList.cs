namespace ModularMonolith.Common;

public sealed record PagedList<T>(
    IReadOnlyCollection<T> Items,
    int Page,
    int PageSize,
    int TotalCount)
{
    public bool HasNextPage => Page * PageSize < TotalCount;

    public bool HasPreviousPage => Page > 1;
}

public static class Paging
{
    public const int DefaultPageSize = 25;
    public const int MaxPageSize = 100;

    /// <summary>Clamps a requested page to at least 1 and the page size to 1..<see cref="MaxPageSize"/>.</summary>
    public static (int Page, int PageSize, int Offset) Normalize(int page, int pageSize)
    {
        int normalizedPage = Math.Max(1, page);
        int normalizedSize = Math.Clamp(pageSize, 1, MaxPageSize);
        return (normalizedPage, normalizedSize, (normalizedPage - 1) * normalizedSize);
    }
}
