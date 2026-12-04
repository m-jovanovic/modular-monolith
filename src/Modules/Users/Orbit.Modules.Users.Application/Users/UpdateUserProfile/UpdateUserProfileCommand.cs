using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Users.Application.Users.UpdateUserProfile;

public sealed record UpdateUserProfileCommand(Guid UserId, string FirstName, string LastName) : ICommand;
