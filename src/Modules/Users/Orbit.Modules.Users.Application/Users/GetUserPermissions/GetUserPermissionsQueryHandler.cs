using System.Data.Common;
using Dapper;
using Orbit.Common.Application.Authorization;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;

namespace Orbit.Modules.Users.Application.Users.GetUserPermissions;

internal sealed class GetUserPermissionsQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetUserPermissionsQuery, PermissionsResponse>
{
    public async Task<Result<PermissionsResponse>> Handle(
        GetUserPermissionsQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT DISTINCT
                u.id AS UserId,
                rp.permission_code AS Permission
            FROM users.users u
            JOIN users.user_roles ur ON ur.user_id = u.id
            JOIN users.role_permissions rp ON rp.role_name = ur.role_name
            WHERE u.identity_id = @IdentityId AND u.is_active = TRUE
            """;

        List<UserPermissionRow> rows = (await connection.QueryAsync<UserPermissionRow>(sql, query)).AsList();

        if (rows.Count == 0)
        {
            return Result.Failure<PermissionsResponse>(
                Error.NotFound("Users.PermissionsNotFound", $"No active permissions found for identity '{query.IdentityId}'."));
        }

        return new PermissionsResponse(
            rows[0].UserId,
            rows.Select(r => r.Permission).ToHashSet(StringComparer.Ordinal));
    }

    private sealed class UserPermissionRow
    {
        public Guid UserId { get; init; }
        public string Permission { get; init; } = string.Empty;
    }
}
