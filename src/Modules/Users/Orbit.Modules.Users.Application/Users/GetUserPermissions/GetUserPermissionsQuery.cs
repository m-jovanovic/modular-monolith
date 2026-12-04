using Orbit.Common.Application.Authorization;
using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Users.Application.Users.GetUserPermissions;

public sealed record GetUserPermissionsQuery(string IdentityId) : IQuery<PermissionsResponse>;
