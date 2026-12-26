using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.Extensions.Options;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using Xunit;

namespace ModularMonolith.UnitTests.EventBus;

public sealed class EventBusDiagnosticsTests
{
    public sealed record SampleIntegrationEvent(Guid Id, DateTime OccurredOnUtc) : IntegrationEvent(Id, OccurredOnUtc);

    private sealed class SampleHandler : IntegrationEventHandler<SampleIntegrationEvent>
    {
        public override Task Handle(SampleIntegrationEvent integrationEvent, CancellationToken cancellationToken = default) =>
            Task.CompletedTask;
    }

    /// <summary>Answers no depth query until all of them have arrived, and then only if it responds.</summary>
    private sealed class DepthBus(int expected, bool responds) : IEventBus
    {
        private readonly TaskCompletionSource _all = new(TaskCreationOptions.RunContinuationsAsynchronously);
        private int _asked;

        public int Asked => Volatile.Read(ref _asked);

        public string TransportName => "depths";

        public Task PublishAsync<TIntegrationEvent>(TIntegrationEvent integrationEvent, CancellationToken cancellationToken = default)
            where TIntegrationEvent : IIntegrationEvent => Task.CompletedTask;

        public ValueTask<int> GetPendingCountAsync(string subscriptionName, CancellationToken cancellationToken = default) =>
            AnswerAsync(3);

        public ValueTask<int> GetDeadLetterCountAsync(string subscriptionName, CancellationToken cancellationToken = default) =>
            AnswerAsync(7);

        public Task<Result<int>> RedriveAsync(string subscriptionName, CancellationToken cancellationToken = default) =>
            Task.FromResult<Result<int>>(0);

        private async ValueTask<int> AnswerAsync(int depth)
        {
            if (Interlocked.Increment(ref _asked) == expected && responds)
            {
                _all.SetResult();
            }

            await _all.Task;
            return depth;
        }
    }

    [Theory]
    [InlineData(true, 1, 3, 7)]
    [InlineData(false, 2, 0, 0)] // The second snapshot joins the read that still runs instead of asking again.
    public async Task Snapshot_reads_every_queue_depth_at_once_and_does_not_wait_for_a_broker_that_hangs(
        bool responds, int snapshots, int pending, int deadLetters)
    {
        EventBusSubscriptions subscriptions = new([
            EventBusSubscription.Create<SampleIntegrationEvent, SampleHandler>("orders.sample"),
            EventBusSubscription.Create<SampleIntegrationEvent, SampleHandler>("shipments.sample")
        ]);
        DepthBus bus = new(expected: 4, responds);
        SubscriptionDispatcher dispatcher = new(
            subscriptions, null!, Options.Create(new EventBusOptions()), NullLogger<SubscriptionDispatcher>.Instance);
        EventBusDiagnostics diagnostics = new(bus, subscriptions, dispatcher);

        for (int i = 0; i < snapshots; i++)
        {
            EventBusSnapshot snapshot = await diagnostics.GetSnapshotAsync();

            Assert.Equal(2, snapshot.Subscriptions.Count);
            Assert.All(snapshot.Subscriptions, row =>
                Assert.Equal((pending, deadLetters), (row.PendingMessages, row.DeadLetterQueueMessages)));
        }

        Assert.Equal(4, bus.Asked);
    }
}
