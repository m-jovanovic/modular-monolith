using Orbit.Common.Domain;

namespace Orbit.Common.Application.Exceptions;

public sealed class OrbitException : Exception
{
    public OrbitException(string requestName, Error? error = null, Exception? innerException = null)
        : base("Application exception occurred.", innerException)
    {
        RequestName = requestName;
        Error = error;
    }

    public string RequestName { get; }

    public Error? Error { get; }
}
