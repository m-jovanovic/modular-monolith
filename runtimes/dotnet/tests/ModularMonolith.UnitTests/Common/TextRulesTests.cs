using System.Text.Json;
using System.Text.Json.Serialization;
using FluentValidation;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using Xunit;

namespace ModularMonolith.UnitTests.Common;

public sealed class TextRulesTests
{
    private static readonly JsonSerializerOptions Options = new(JsonSerializerDefaults.Web)
    {
        Converters = { new RequestTextConverter() }
    };

    [Fact]
    public async Task Lengths_CountCodePoints()
    {
        InlineValidator<Body> validator = new();
        validator.RuleFor(b => b.Name).MinCodePoints(2).MaxCodePoints(3);

        Assert.Null(await validator.ValidateToErrorAsync(new Body("😀😀😀", "")));
        Assert.Equal("Name.MinLength", await CodeOf("😀"));
        Assert.Equal("Name.MaxLength", await CodeOf("😀😀😀😀"));

        async Task<string> CodeOf(string name) =>
            Assert.Single(Assert.IsType<ValidationError>(await validator.ValidateToErrorAsync(new Body(name, ""))).Errors).Code;
    }

    [Theory]
    [InlineData(null, true)]
    [InlineData("?search=caf%C3%A9+100%", true)]
    [InlineData("?search=a%00b", false)]
    [InlineData("?search=%FF", false)]
    [InlineData("?search=%ED%A0%80", false)]
    public void Query_MustDecodeToTextWithoutNul(string? query, bool readable) =>
        Assert.Equal(readable, TextRules.IsReadableQuery(query));

    [Fact]
    public void RequestBody_RejectsNulAndLoneSurrogates_ExceptNulInAPassword()
    {
        Assert.Equal("a\0b", Parse("""{"name":"ok","password":"a\u0000b"}""")!.Password);
        Assert.Throws<JsonException>(() => Parse("""{"name":"a\u0000b"}"""));
        Assert.Throws<JsonException>(() => Parse("""{"name":"\ud800"}"""));

        static Body? Parse(string json) => JsonSerializer.Deserialize<Body>(json, Options);
    }

    private sealed record Body(string Name, [property: JsonConverter(typeof(PasswordTextConverter))] string Password);
}
