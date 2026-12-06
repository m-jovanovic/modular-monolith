using FluentValidation;
using FluentValidation.Results;
using ModularMonolith.Common.Domain;

namespace ModularMonolith.Common;

public static class ValidatorExtensions
{
    /// <summary>
    /// Runs the validator and returns a <see cref="ValidationError"/> when it fails, or <c>null</c> when the input is valid.
    /// </summary>
    public static async Task<Error?> ValidateToErrorAsync<T>(
        this IValidator<T> validator,
        T instance,
        CancellationToken cancellationToken = default)
    {
        ValidationResult result = await validator.ValidateAsync(instance, cancellationToken);

        return result.IsValid
            ? null
            : new ValidationError(result.Errors.Select(f => Error.Problem(f.ErrorCode, f.ErrorMessage)).ToArray());
    }
}
