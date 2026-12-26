using System.Buffers.Binary;
using System.Net;
using System.Net.Sockets;
using ModularMonolith.Common.Database;
using Npgsql;
using Xunit;

namespace ModularMonolith.UnitTests.Common;

public sealed class DatabaseStartupTests
{
    [Fact]
    public async Task WaitForConnection_TriesAgainUntilTheServerAnswers_AndLeavesARefusedLoginToTheFirstQuery()
    {
        using TcpListener free = new(IPAddress.Loopback, 0);
        free.Start();
        int port = ((IPEndPoint)free.LocalEndpoint).Port;
        free.Stop();
        await using NpgsqlDataSource dataSource = DataSourceFor(port);

        Task waiting = DatabaseStartup.WaitForConnectionAsync(dataSource, TimeSpan.FromSeconds(30));
        await Task.Delay(700);
        Assert.False(waiting.IsCompleted);

        using TcpListener server = new(IPAddress.Loopback, port);
        server.Start();
        using TcpClient client = await server.AcceptTcpClientAsync().WaitAsync(TimeSpan.FromSeconds(10));
        await RefuseLoginAsync(client.GetStream());
        await waiting.WaitAsync(TimeSpan.FromSeconds(10));
    }

    [Fact]
    public async Task WaitForConnection_ThrowsTheConnectionErrorAfterTheLimit()
    {
        await using NpgsqlDataSource dataSource = DataSourceFor(1);
        await Assert.ThrowsAsync<NpgsqlException>(() =>
            DatabaseStartup.WaitForConnectionAsync(dataSource, TimeSpan.FromMilliseconds(100)));
    }

    private static NpgsqlDataSource DataSourceFor(int port) =>
        NpgsqlDataSource.Create(
            $"Host=127.0.0.1;Port={port};Database=unused;Username=unused;Password=unused;SSL Mode=Disable;GSS Encryption Mode=Disable");

    private static async Task RefuseLoginAsync(NetworkStream stream)
    {
        byte[] startup = new byte[1024];
        Assert.NotEqual(0, await stream.ReadAsync(startup));
        byte[] fields = "SFATAL\0VFATAL\0C28P01\0Mpassword authentication failed\0\0"u8.ToArray();
        byte[] error = new byte[5 + fields.Length];
        error[0] = (byte)'E';
        BinaryPrimitives.WriteInt32BigEndian(error.AsSpan(1), 4 + fields.Length);
        fields.CopyTo(error, 5);
        await stream.WriteAsync(error);
    }
}
