using System.Data.Common;
using Dapper;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Npgsql;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;

namespace ModularMonolith.Modules.Users.Features.Users;

public sealed record GetUsersQuery;

internal sealed class GetUsersQueryHandler(NpgsqlDataSource dataSource)
{
    public async Task<Result<IReadOnlyCollection<UserResponse>>> Handle(
        GetUsersQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                u.id AS Id,
                u.email AS Email,
                u.first_name AS FirstName,
                u.last_name AS LastName,
                u.is_active AS IsActive,
                u.created_at_utc AS CreatedAtUtc,
                ur.role_name AS RoleName
            FROM users.users u
            LEFT JOIN users.user_roles ur ON ur.user_id = u.id
            ORDER BY u.created_at_utc DESC
            """;

        IEnumerable<UserFlatRow> rows = await connection.QueryAsync<UserFlatRow>(sql);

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

        return Result.Success<IReadOnlyCollection<UserResponse>>(users);
    }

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
            GetUsersQueryHandler handler,
            CancellationToken cancellationToken) =>
        {
            Result<IReadOnlyCollection<UserResponse>> result =
                await handler.Handle(new GetUsersQuery(), cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyUser)
        .WithTags(Tags.Users);
    }
}
