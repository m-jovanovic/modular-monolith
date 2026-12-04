using Orbit.Common.Application.Messaging;
using Orbit.Modules.Users.Application.Users.GetUser;

namespace Orbit.Modules.Users.Application.Users.GetUsers;

public sealed record GetUsersQuery : IQuery<IReadOnlyCollection<UserResponse>>;
