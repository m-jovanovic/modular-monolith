using ModularMonolith.Common.Domain;

namespace ModularMonolith.Common;

public sealed class AppException : Exception
{
    public AppException(string requestName, Error? error = null, Exception? innerException = null)
        : base(Describe(requestName, error), innerException)
    {
        RequestName = requestName;
        Error = error;
    }

    public string RequestName { get; }

    public Error? Error { get; }

    // The event bus stores this message with a dead letter, so it names the request and the cause.
    private static string Describe(string requestName, Error? error) => error switch
    {
        null => $"'{requestName}' failed.",
        ValidationError validation =>
            $"'{requestName}' failed: {string.Join("; ", validation.Errors.Select(e => $"{e.Code}: {e.Description}"))}",
        _ => $"'{requestName}' failed: {error.Code}: {error.Description}"
    };
}
