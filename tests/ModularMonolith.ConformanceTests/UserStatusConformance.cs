using System.Net;
using System.Net.Http.Json;
using System.Text.Json;
using Xunit;

namespace ModularMonolith.ConformanceTests;

/// <summary>
/// A deactivated user loses access at once, with a token that is still valid too, and gets it back when activated.
/// The last active administrator can neither be deactivated nor lose the role.
/// </summary>
public sealed partial class PolyglotRuntimeConformanceTests
{
    /// <summary>Expects <paramref name="owner"/> to be the only administrator, and leaves it that way.</summary>
    private static async Task VerifyUserStatusAsync(Uri baseUri, HttpClient owner, HttpClient second)
    {
        Guid ownerId = await GetIdAsync(owner);
        Guid secondId = await GetIdAsync(second);

        Assert.Equal(HttpStatusCode.NoContent, await SetActiveAsync(owner, secondId, false));
        Assert.Equal(HttpStatusCode.NoContent, await SetActiveAsync(owner, secondId, false));
        Assert.Equal(HttpStatusCode.Unauthorized, (await second.GetAsync("/api/users/me")).StatusCode);
        using HttpClient anonymous = new() { BaseAddress = baseUri };
        using (HttpResponseMessage login = await anonymous.PostAsJsonAsync("/api/users/login",
            new { email = "second@example.com", password = "Second!Passw0rd" }))
        {
            Assert.Equal(HttpStatusCode.BadRequest, login.StatusCode);
            Assert.Equal("Users.Deactivated", await TitleAsync(login));
        }

        Assert.Equal(HttpStatusCode.NoContent, await SetActiveAsync(owner, secondId, true));
        Assert.Equal(HttpStatusCode.OK, (await second.GetAsync("/api/users/me")).StatusCode);

        // A deactivated administrator does not count as one that remains.
        Assert.Equal(HttpStatusCode.NoContent, await SetRoleAsync(owner, secondId, "Admin"));
        Assert.Equal(HttpStatusCode.NoContent, await SetActiveAsync(owner, secondId, false));
        foreach ((string path, object body) in new (string, object)[]
        {
            ($"/api/users/{ownerId}/status", new { isActive = false }),
            ($"/api/users/{ownerId}/role", new { roleName = "Customer" })
        })
        {
            using HttpResponseMessage refused = await owner.PutAsJsonAsync(path, body);
            Assert.Equal(HttpStatusCode.Conflict, refused.StatusCode);
            Assert.Equal("Users.LastAdministrator", await TitleAsync(refused));
        }

        Assert.Equal(HttpStatusCode.NoContent, await SetRoleAsync(owner, ownerId, "Admin"));
        Assert.Equal(HttpStatusCode.NoContent, await SetActiveAsync(owner, secondId, true));

        // Two administrators who remove each other at the same moment: one of them stays.
        for (int round = 0; round < 10; round++)
        {
            bool deactivate = round % 2 == 0;
            HttpStatusCode[] outcomes = await Task.WhenAll(
                deactivate ? SetActiveAsync(owner, secondId, false) : SetRoleAsync(owner, secondId, "Customer"),
                deactivate ? SetActiveAsync(second, ownerId, false) : SetRoleAsync(second, ownerId, "Customer"));
            Assert.Single(outcomes, HttpStatusCode.NoContent);
            Assert.Single(outcomes, status => status is HttpStatusCode.Conflict or HttpStatusCode.Forbidden or HttpStatusCode.Unauthorized);

            (HttpClient winner, Guid loserId) = outcomes[0] == HttpStatusCode.NoContent ? (owner, secondId) : (second, ownerId);
            Assert.Equal(HttpStatusCode.NoContent, await SetActiveAsync(winner, loserId, true));
            Assert.Equal(HttpStatusCode.NoContent, await SetRoleAsync(winner, loserId, "Admin"));
        }

        Assert.Equal(HttpStatusCode.NoContent, await SetRoleAsync(owner, secondId, "Customer"));

        static async Task<Guid> GetIdAsync(HttpClient client)
        {
            using JsonDocument me = JsonDocument.Parse(await client.GetStringAsync("/api/users/me"));
            return me.RootElement.GetProperty("id").GetGuid();
        }

        static async Task<string?> TitleAsync(HttpResponseMessage response)
        {
            using JsonDocument problem = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
            return problem.RootElement.GetProperty("title").GetString();
        }

        static Task<HttpStatusCode> SetActiveAsync(HttpClient client, Guid userId, bool isActive) =>
            PutAsync(client, $"/api/users/{userId}/status", new { isActive });

        static Task<HttpStatusCode> SetRoleAsync(HttpClient client, Guid userId, string roleName) =>
            PutAsync(client, $"/api/users/{userId}/role", new { roleName });

        static async Task<HttpStatusCode> PutAsync(HttpClient client, string path, object body)
        {
            using HttpResponseMessage response = await client.PutAsJsonAsync(path, body);
            return response.StatusCode;
        }
    }
}
