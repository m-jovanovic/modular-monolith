using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Options;
using ModularMonolith.Common;
using ModularMonolith.Common.Outbox;
using Xunit;

namespace ModularMonolith.UnitTests.Common;

public sealed class OutboxRetryTests
{
    [Theory]
    [InlineData("0")]
    [InlineData("-1")]
    public async Task Startup_RejectsNonpositiveMaxAttempts(string configured)
    {
        using IHost host = BuildHost(configured);
        OptionsValidationException error = await Assert.ThrowsAsync<OptionsValidationException>(() => host.StartAsync());
        Assert.Contains("Outbox:MaxAttempts", error.Message, StringComparison.Ordinal);
    }

    [Theory]
    [InlineData("1", 1)]
    [InlineData(null, 10)]
    public async Task Startup_AcceptsOneAttemptAndTheDefault(string? configured, int expected)
    {
        using IHost host = BuildHost(configured);
        await host.StartAsync();
        Assert.Equal(expected, host.Services.GetRequiredService<IOptions<OutboxOptions>>().Value.MaxAttempts);
        await host.StopAsync();
    }

    private static IHost BuildHost(string? maxAttempts)
    {
        HostApplicationBuilder builder = Host.CreateEmptyApplicationBuilder(new HostApplicationBuilderSettings());
        builder.Configuration["Jwt:SecretKey"] = new string('k', 64);
        if (maxAttempts is not null)
        {
            builder.Configuration["Outbox:MaxAttempts"] = maxAttempts;
        }

        builder.Services.AddCommonInfrastructure(builder.Configuration, "outbox-tests", isDevelopment: false);
        return builder.Build();
    }

    [Theory]
    [InlineData(0, 0, 30, 1, 1)]
    [InlineData(0, -60, 30, 1, 1)] // clocks of two instances can differ
    [InlineData(1, 20, 30, 1, 5)]
    [InlineData(1, 44, 30, 2, 11)]
    [InlineData(3, 116, 30, 4, 29)]
    [InlineData(4, 120, 30, 5, 30)] // from here on every attempt counts and waits the full delay
    [InlineData(9, 3600, 30, 10, 30)]
    [InlineData(0, 0, 1, 1, 1)]
    [InlineData(1, 0, 1, 2, 1)]
    [InlineData(1, 0, 0, 2, 0)]
    public void FailedMessage_IsRetriedSoon_WhileItIsYoung(
        int attempts, int ageSeconds, int longestDelaySeconds, int expectedAttempts, int expectedDelaySeconds)
    {
        OutboxOptions options = new() { RetryDelaySeconds = longestDelaySeconds };

        (int Attempts, TimeSpan Delay) next = options.NextAttempt(attempts, TimeSpan.FromSeconds(ageSeconds));

        Assert.Equal((expectedAttempts, TimeSpan.FromSeconds(expectedDelaySeconds)), next);
    }
}
