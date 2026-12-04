using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Users.Application.Users.ChangeUserRole;

public sealed record ChangeUserRoleCommand(Guid UserId, string RoleName) : ICommand;
