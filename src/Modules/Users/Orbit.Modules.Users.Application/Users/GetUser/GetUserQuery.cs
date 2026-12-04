using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Users.Application.Users.GetUser;

public sealed record GetUserQuery(Guid UserId) : IQuery<UserResponse>;
