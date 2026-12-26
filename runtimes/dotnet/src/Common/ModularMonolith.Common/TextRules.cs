using System.Net;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Text.Unicode;
using FluentValidation;
using FluentValidation.Validators;

namespace ModularMonolith.Common;

/// <summary>
/// The text rules every runtime shares: a length is a number of Unicode code points, as PostgreSQL counts it, and
/// NUL (U+0000) makes a request unreadable, because PostgreSQL cannot store it.
/// </summary>
public static class TextRules
{
    public static int CodePointLength(string text) => text.EnumerateRunes().Count();

    /// <summary>Whether a query string decodes to valid UTF-8 without NUL.</summary>
    public static bool IsReadableQuery(string? query)
    {
        if (string.IsNullOrEmpty(query))
        {
            return true;
        }

        byte[] encoded = Encoding.UTF8.GetBytes(query);
        byte[] decoded = WebUtility.UrlDecodeToBytes(encoded, 0, encoded.Length);
        return Utf8.IsValid(decoded) && !decoded.Contains((byte)0);
    }

    /// <summary><c>MinimumLength</c>, counted in code points.</summary>
    public static IRuleBuilderOptions<T, string?> MinCodePoints<T>(this IRuleBuilder<T, string?> rule, int min) =>
        rule.SetValidator(new MinCodePointsValidator<T>(min));

    /// <summary><c>MaximumLength</c>, counted in code points.</summary>
    public static IRuleBuilderOptions<T, string?> MaxCodePoints<T>(this IRuleBuilder<T, string?> rule, int max) =>
        rule.SetValidator(new MaxCodePointsValidator<T>(max));

    // Both keep the name of the built-in validator, so the error code and the message stay the same.
    private sealed class MinCodePointsValidator<T>(int min) : PropertyValidator<T, string?>
    {
        public override string Name => "MinimumLengthValidator";

        public override bool IsValid(ValidationContext<T> context, string? value)
        {
            if (value is null || CodePointLength(value) >= min)
            {
                return true;
            }

            context.MessageFormatter.AppendArgument("MinLength", min).AppendArgument("TotalLength", CodePointLength(value));
            return false;
        }

        protected override string GetDefaultMessageTemplate(string errorCode) => Localized(errorCode, Name);
    }

    private sealed class MaxCodePointsValidator<T>(int max) : PropertyValidator<T, string?>
    {
        public override string Name => "MaximumLengthValidator";

        public override bool IsValid(ValidationContext<T> context, string? value)
        {
            if (value is null || CodePointLength(value) <= max)
            {
                return true;
            }

            context.MessageFormatter.AppendArgument("MaxLength", max).AppendArgument("TotalLength", CodePointLength(value));
            return false;
        }

        protected override string GetDefaultMessageTemplate(string errorCode) => Localized(errorCode, Name);
    }
}

/// <summary>Reads every string of a request body and rejects NUL, so the body counts as unreadable JSON.</summary>
public sealed class RequestTextConverter : JsonConverter<string>
{
    public override string? Read(ref Utf8JsonReader reader, Type typeToConvert, JsonSerializerOptions options)
    {
        string? text = reader.GetString();
        return text?.Contains('\0') == true
            ? throw new JsonException("Text must not contain U+0000.")
            : text;
    }

    public override void Write(Utf8JsonWriter writer, string value, JsonSerializerOptions options) =>
        writer.WriteStringValue(value);
}

/// <summary>For a password in a request body: it is hashed and never stored, so any character is allowed.</summary>
public sealed class PasswordTextConverter : JsonConverter<string>
{
    public override string? Read(ref Utf8JsonReader reader, Type typeToConvert, JsonSerializerOptions options) =>
        reader.GetString();

    public override void Write(Utf8JsonWriter writer, string value, JsonSerializerOptions options) =>
        writer.WriteStringValue(value);
}
