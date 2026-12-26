using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using ModularMonolith.Common.Domain;

namespace ModularMonolith.Common.Web;

public static class ApiResults
{
    public static IResult Problem(Result result) =>
        result switch
        {
            Ok => throw new InvalidOperationException("Cannot convert a successful result into a problem response."),
            Error error => Problem(error)
        };

    public static IResult Problem(Error error)
    {
        if (error == Error.None)
        {
            throw new InvalidOperationException("Cannot convert Error.None into a problem response.");
        }

        return Microsoft.AspNetCore.Http.Results.Problem(
            title: error.Type == ErrorType.Failure ? "Server failure" : error.Code,
            detail: error.Type == ErrorType.Failure ? "An unexpected error occurred." : error.Description,
            type: GetType(error.Type),
            statusCode: GetStatusCode(error.Type),
            extensions: GetErrors(error));

        static string GetType(ErrorType errorType) =>
            errorType switch
            {
                ErrorType.Validation => "https://tools.ietf.org/html/rfc7231#section-6.5.1",
                ErrorType.Problem => "https://tools.ietf.org/html/rfc7231#section-6.5.1",
                ErrorType.NotFound => "https://tools.ietf.org/html/rfc7231#section-6.5.4",
                ErrorType.Conflict => "https://tools.ietf.org/html/rfc7231#section-6.5.8",
                ErrorType.Unavailable => "https://tools.ietf.org/html/rfc7231#section-6.6.4",
                _ => "https://tools.ietf.org/html/rfc7231#section-6.6.1"
            };

        static int GetStatusCode(ErrorType errorType) =>
            errorType switch
            {
                ErrorType.Validation => StatusCodes.Status400BadRequest,
                ErrorType.Problem => StatusCodes.Status400BadRequest,
                ErrorType.NotFound => StatusCodes.Status404NotFound,
                ErrorType.Conflict => StatusCodes.Status409Conflict,
                ErrorType.Unavailable => StatusCodes.Status503ServiceUnavailable,
                _ => StatusCodes.Status500InternalServerError
            };

        static Dictionary<string, object?>? GetErrors(Error err)
        {
            if (err is not ValidationError validationError)
            {
                return null;
            }

            return new Dictionary<string, object?>
            {
                { "errors", validationError.Errors }
            };
        }
    }
}

public static class ResultExtensions
{
    public static TOut Match<TOut>(
        this Result result,
        Func<TOut> onSuccess,
        Func<Error, TOut> onFailure) =>
        result switch
        {
            Ok => onSuccess(),
            Error error => onFailure(error)
        };

    public static TOut Match<TIn, TOut>(
        this Result<TIn> result,
        Func<TIn, TOut> onSuccess,
        Func<Error, TOut> onFailure)
        where TIn : notnull =>
        result switch
        {
            TIn value => onSuccess(value),
            Error error => onFailure(error)
        };
}

public static class StatusCodeProblems
{
    /// <summary>
    /// Unknown routes, non-UUID path ids (404), unsupported methods (405), oversized bodies (413) and unsupported
    /// media types (415) answer with ProblemDetails.
    /// </summary>
    public static IApplicationBuilder UseRoutingProblemDetails(this IApplicationBuilder app) =>
        app.UseStatusCodePages(async context =>
        {
            HttpContext http = context.HttpContext;
            int status = http.Response.StatusCode;
            if (status is StatusCodes.Status405MethodNotAllowed
                    or StatusCodes.Status413PayloadTooLarge
                    or StatusCodes.Status415UnsupportedMediaType ||
                (status == StatusCodes.Status404NotFound && http.GetEndpoint() is null))
            {
                await For(status).ExecuteAsync(http);
            }
        });

    /// <summary>
    /// Refuses a query string with NUL or invalid UTF-8 like any other unreadable input: a 400 with
    /// <c>Request.InvalidJson</c>, written by <see cref="GlobalExceptionHandler"/>.
    /// </summary>
    public static IApplicationBuilder UseReadableQueryStrings(this IApplicationBuilder app) =>
        app.Use((http, next) => http.GetEndpoint() is null || TextRules.IsReadableQuery(http.Request.QueryString.Value)
            ? next(http)
            : throw new BadHttpRequestException("The query string is not readable text."));

    internal static IResult For(int statusCode) => statusCode switch
    {
        StatusCodes.Status404NotFound =>
            Problem(statusCode, "General.NotFound", "https://tools.ietf.org/html/rfc7231#section-6.5.4"),
        StatusCodes.Status405MethodNotAllowed =>
            Problem(statusCode, "General.MethodNotAllowed", "https://tools.ietf.org/html/rfc7231#section-6.5.5"),
        StatusCodes.Status413PayloadTooLarge =>
            Problem(statusCode, "Request.TooLarge", "https://tools.ietf.org/html/rfc9110#section-15.5.14", "The request body is too large."),
        StatusCodes.Status415UnsupportedMediaType =>
            Problem(statusCode, "Request.UnsupportedMediaType", "https://tools.ietf.org/html/rfc9110#section-15.5.16", "The request body must be application/json."),
        _ => Microsoft.AspNetCore.Http.Results.Problem(statusCode: statusCode)
    };

    private static IResult Problem(int statusCode, string title, string type, string? detail = null) =>
        Microsoft.AspNetCore.Http.Results.Problem(title: title, type: type, detail: detail, statusCode: statusCode);
}
