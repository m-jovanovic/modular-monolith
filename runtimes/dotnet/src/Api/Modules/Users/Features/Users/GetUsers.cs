using System.Data.Common;
using Dapper;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using ModularMonolith.Common;
using ModularMonolith.Common.Database;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;
using Npgsql;

namespace ModularMonolith.Modules.Users.Features.Users;

public sealed record GetUsersQuery(
    int Page = 1,
    int PageSize = Paging.DefaultPageSize,
    string? SearchTerm = null,
    string? Role = null,
    string? Status = null);

internal sealed class GetUsersQueryHandler(NpgsqlDataSource dataSource)
{
    public async Task<Result<PagedList<UserResponse>>> Handle(
        GetUsersQuery query,
        CancellationToken cancellationToken = default)
    {
        (int page, int pageSize, long offset) = Paging.Normalize(query.Page, query.PageSize);
        string? searchPattern = string.IsNullOrWhiteSpace(query.SearchTerm)
            ? null
            : $"%{query.SearchTerm.Trim()}%";
        string? role = string.IsNullOrWhiteSpace(query.Role) ? null : query.Role.Trim();
        string? status = string.IsNullOrWhiteSpace(query.Status) ? null : query.Status.Trim();
        string where = SqlFilters.Where(
            searchPattern is null ? null : "(first_name || ' ' || last_name || ' ' || email) COLLATE pg_c_utf8 ILIKE @SearchPattern",
            role is null ? null : "id IN (SELECT r.user_id FROM users.user_roles r WHERE r.role_name = @Role)",
            status is null ? null : "(CASE WHEN is_active THEN 'Active' ELSE 'Deactivated' END) = @Status");
        await using DbConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);

        await using SqlMapper.GridReader multi = await connection.QueryMultipleAsync(
            new CommandDefinition(
                Sql(where),
                new { SearchPattern = searchPattern, Role = role, Status = status, PageSize = pageSize, Offset = offset },
                cancellationToken: cancellationToken));
        int totalCount = await multi.ReadSingleAsync<int>();
        IEnumerable<UserFlatRow> rows = await multi.ReadAsync<UserFlatRow>();

        UserResponse[] users = rows
            .GroupBy(r => r.Id)
            .Select(g =>
            {
                UserFlatRow head = g.First();
                string[] roles = g
                    .Where(x => !string.IsNullOrWhiteSpace(x.RoleName))
                    .Select(x => x.RoleName!)
                    .Distinct(StringComparer.Ordinal)
                    .OrderBy(x => x, StringComparer.Ordinal)
                    .ToArray();

                return new UserResponse(
                    head.Id,
                    head.Email,
                    head.FirstName,
                    head.LastName,
                    head.IsActive,
                    head.CreatedAtUtc,
                    roles);
            })
            .ToArray();

        return new PagedList<UserResponse>(users, page, pageSize, totalCount);
    }

    private static string Sql(string where) =>
        $"""
        SELECT COUNT(*)::int FROM users.users {where};

        SELECT
            u.id AS Id,
            u.email AS Email,
            u.first_name AS FirstName,
            u.last_name AS LastName,
            u.is_active AS IsActive,
            u.created_at_utc AS CreatedAtUtc,
            ur.role_name AS RoleName
        FROM (
            SELECT id, email, first_name, last_name, is_active, created_at_utc
            FROM users.users
            {where}
            ORDER BY created_at_utc DESC, id DESC
            LIMIT @PageSize OFFSET @Offset
        ) u
        LEFT JOIN users.user_roles ur ON ur.user_id = u.id
        ORDER BY u.created_at_utc DESC, u.id DESC
        """;

    private sealed class UserFlatRow
    {
        public Guid Id { get; init; }
        public string Email { get; init; } = string.Empty;
        public string FirstName { get; init; } = string.Empty;
        public string LastName { get; init; } = string.Empty;
        public bool IsActive { get; init; }
        public DateTime CreatedAtUtc { get; init; }
        public string? RoleName { get; init; }
    }
}

internal static class GetUsersEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/users", async (
            string? search,
            string? role,
            string? status,
            int? page,
            int? pageSize,
            GetUsersQueryHandler handler,
            CancellationToken cancellationToken) =>
        {
            Result<PagedList<UserResponse>> result = await handler.Handle(
                new GetUsersQuery(page ?? 1, pageSize ?? Paging.DefaultPageSize, search, role, status),
                cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyUser)
        .WithTags(Tags.Users);
    }
}
