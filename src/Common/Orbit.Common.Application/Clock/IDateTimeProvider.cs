namespace Orbit.Common.Application.Clock;

public interface IDateTimeProvider
{
    DateTime UtcNow { get; }
}
