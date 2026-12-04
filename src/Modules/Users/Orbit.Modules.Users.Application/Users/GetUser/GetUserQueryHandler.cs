using System.Data.Common;
using Dapper;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Users.Domain.Users;

namespace Orbit.Modules.Users.Application.Users.GetUser;

internal sealed class GetUserQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetUserQuery, UserResponse>
{
    public async Task<Result<UserResponse>> Handle(GetUserQuery query, CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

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
            WHERE u.id = @UserId
            """;

        IEnumerable<UserRow> rows = await connection.QueryAsync<UserRow>(sql, query);
        UserRow[] materialized = rows.ToArray();

        if (materialized.Length == 0)
        {
            return Result.Failure<UserResponse>(UserErrors.NotFound(query.UserId));
        }

        UserRow first = materialized[0];
        string[] roles = materialized
            .Where(r => !string.IsNullOrWhiteSpace(r.RoleName))
            .Select(r => r.RoleName!)
            .Distinct(StringComparer.Ordinal)
            .OrderBy(r => r, StringComparer.Ordinal)
            .ToArray();

        return new UserResponse(
            first.Id,
            first.Email,
            first.FirstName,
            first.LastName,
            first.IsActive,
            first.CreatedAtUtc,
            roles);
    }

    private sealed class UserRow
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
