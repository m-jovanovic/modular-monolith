using System.Net;
using System.Net.Http.Json;
using System.Text.Json;
using DotNet.Testcontainers.Builders;
using DotNet.Testcontainers.Containers;
using Xunit;

namespace ModularMonolith.ConformanceTests;

/// <summary>
/// An installation without demo data starts without users. The configured account becomes its administrator, once:
/// a later start with other settings changes nothing.
/// </summary>
public sealed partial class PolyglotRuntimeConformanceTests
{
    private static async Task VerifyFirstAdministratorAsync(ContainerBuilder freshHost)
    {
        const string email = "owner@example.com";
        const string password = "Owner!Passw0rd";

        await StartAsync(email, password, async baseUri =>
        {
            using HttpClient owner = await CreateAuthenticatedClientAsync(baseUri, email, password);
            using JsonDocument users = JsonDocument.Parse(await owner.GetStringAsync("/api/users"));
            JsonElement user = Assert.Single(users.RootElement.GetProperty("items").EnumerateArray());
            Assert.Equal("Admin", Assert.Single(user.GetProperty("roles").EnumerateArray()).GetString());

            // Registration stays open to everybody and never gives more than Customer.
            using HttpClient anonymous = new() { BaseAddress = baseUri };
            using HttpResponseMessage registered = await anonymous.PostAsJsonAsync("/api/users/register",
                new { email = "second@example.com", password = "Second!Passw0rd", firstName = "Ada", lastName = "Lovelace" });
            Assert.Equal(HttpStatusCode.Created, registered.StatusCode);
            using HttpClient second = await CreateAuthenticatedClientAsync(baseUri, "second@example.com", "Second!Passw0rd");
            Assert.Equal(HttpStatusCode.Forbidden, (await second.GetAsync("/api/users")).StatusCode);

            await VerifyUserStatusAsync(baseUri, owner, second);
        });

        await StartAsync("second@example.com", "Second!Passw0rd", async baseUri =>
        {
            using HttpClient second = await CreateAuthenticatedClientAsync(baseUri, "second@example.com", "Second!Passw0rd");
            Assert.Equal(HttpStatusCode.Forbidden, (await second.GetAsync("/api/users")).StatusCode);
        });

        async Task StartAsync(string adminEmail, string adminPassword, Func<Uri, Task> verify)
        {
            await using IContainer host = freshHost
                .WithEnvironment("FirstAdmin__Email", adminEmail)
                .WithEnvironment("FirstAdmin__Password", adminPassword)
                .Build();
            using CancellationTokenSource startTimeout = new(TimeSpan.FromSeconds(60));
            await host.StartAsync(startTimeout.Token);
            await verify(new Uri($"http://{host.Hostname}:{host.GetMappedPublicPort(8080)}"));
        }
    }
}
