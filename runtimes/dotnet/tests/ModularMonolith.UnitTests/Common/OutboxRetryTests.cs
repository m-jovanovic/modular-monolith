using ModularMonolith.Common.Outbox;
using Xunit;

namespace ModularMonolith.UnitTests.Common;

public sealed class OutboxRetryTests
{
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
