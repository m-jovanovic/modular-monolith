using ModularMonolith.Modules.Users.Features.Authentication;
using Xunit;

namespace ModularMonolith.UnitTests.Users;

public sealed class PasswordHasherTests
{
    private const string CanonicalArgon2idVector =
        "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY";

    [Fact]
    public void NativeAndManagedArgon2id_ProduceTheSameHash()
    {
        byte[] salt = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15];

        byte[] native = PasswordHasher.DeriveArgon2idNative("Demo!Admin123", salt, 19_456, 2, 32);
        byte[] managed = PasswordHasher.DeriveArgon2idWithBouncyCastle("Demo!Admin123", salt, 19_456, 2, 32);

        Assert.Equal(managed, native);
    }

    [Fact]
    public void Verify_AcceptsTheCanonicalVectorAndRoundTripsNewHashes()
    {
        Assert.True(PasswordHasher.Verify("Demo!Admin123", CanonicalArgon2idVector));
        Assert.False(PasswordHasher.Verify("Wrong!Password", CanonicalArgon2idVector));

        string hash = PasswordHasher.Hash("Bench!Password123");
        Assert.StartsWith("$argon2id$v=19$m=19456,t=2,p=1$", hash, StringComparison.Ordinal);
        Assert.True(PasswordHasher.Verify("Bench!Password123", hash));
        Assert.False(PasswordHasher.Verify("Bench!Password124", hash));
    }

    [Fact]
    public void Verify_RejectsMalformedOrUnsupportedHashes()
    {
        Assert.False(PasswordHasher.Verify("Demo!Admin123", CanonicalArgon2idVector.Replace("argon2id", "unsupported", StringComparison.Ordinal)));
        Assert.False(PasswordHasher.Verify("Demo!Admin123", ""));
        Assert.False(PasswordHasher.Verify("Demo!Admin123", "$argon2id$v=18$m=19456,t=2,p=1$AAEC$AAAA"));
        Assert.False(PasswordHasher.Verify("Demo!Admin123", "$argon2id$v=19$m=bad,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY"));
        Assert.False(PasswordHasher.Verify("Demo!Admin123", "$argon2id$v=19$x=1$AAECAwQFBgcICQoLDA0ODw$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY"));
        Assert.False(PasswordHasher.Verify("Demo!Admin123", "$argon2id$v=19$m=19456,t=2,p=1$A$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY"));
        Assert.False(PasswordHasher.Verify("Demo!Admin123", "$argon2id$v=19$m=19456,t=2,p=1$***$***"));
    }

    [Fact]
    public void Verify_FallsBackToTheManagedPathForOtherSaltSizes()
    {
        byte[] salt = [9, 8, 7, 6, 5, 4, 3, 2];
        byte[] expected = PasswordHasher.DeriveArgon2idWithBouncyCastle("Demo!Admin123", salt, 8_192, 1, 32);
        string phc = $"$argon2id$v=19$m=8192,t=1,p=1${Convert.ToBase64String(salt).TrimEnd('=')}${Convert.ToBase64String(expected).TrimEnd('=')}";

        Assert.True(PasswordHasher.Verify("Demo!Admin123", phc));
    }

    [Fact]
    public async Task HashAsync_AndVerifyAsync_MatchTheSynchronousPath()
    {
        string hash = await PasswordHasher.HashAsync("Bench!Password123", CancellationToken.None);

        Assert.True(PasswordHasher.Verify("Bench!Password123", hash));
        Assert.True(await PasswordHasher.VerifyAsync("Bench!Password123", hash, CancellationToken.None));
        Assert.False(await PasswordHasher.VerifyAsync("Bench!Password124", hash, CancellationToken.None));
    }

    [Fact]
    public async Task RunAsync_DoesNotUseAThreadPoolThread() =>
        Assert.False(await PasswordHasher.RunAsync(
            new HashingThreads(1), () => Thread.CurrentThread.IsThreadPoolThread, CancellationToken.None));

    [Fact]
    public async Task RunAsync_WhenAHashThrows_ReportsItAndKeepsTheThread()
    {
        HashingThreads oneThread = new(1);

        await Assert.ThrowsAsync<InvalidOperationException>(() => PasswordHasher.RunAsync<bool>(
            oneThread, () => throw new InvalidOperationException(), CancellationToken.None));

        Assert.True(await PasswordHasher.RunAsync(oneThread, () => true, CancellationToken.None));
    }

    [Fact]
    public async Task RunAsync_WhenCancelled_SkipsAWaitingHashAndFinishesARunningOne()
    {
        HashingThreads oneThread = new(1);
        using CancellationTokenSource request = new();
        using ManualResetEventSlim finish = new();
        TaskCompletionSource started = new(TaskCreationOptions.RunContinuationsAsynchronously);
        bool abandonedRan = false;

        Task<bool> running = PasswordHasher.RunAsync(
            oneThread,
            () =>
            {
                started.SetResult();
                finish.Wait();
                return true;
            },
            request.Token);
        await started.Task;
        Task<bool> abandoned = PasswordHasher.RunAsync(oneThread, () => abandonedRan = true, request.Token);
        Task<bool> behind = PasswordHasher.RunAsync(oneThread, () => true, CancellationToken.None);

        await request.CancelAsync();
        Assert.False(running.IsCompleted);
        Assert.False(behind.IsCompleted);

        finish.Set();
        Assert.True(await running);
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => abandoned);
        Assert.True(await behind);
        Assert.False(abandonedRan);
    }
}
