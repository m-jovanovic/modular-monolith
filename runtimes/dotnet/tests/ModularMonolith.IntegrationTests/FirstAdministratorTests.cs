using System.Collections.Concurrent;
using System.Net;
using System.Net.Http.Headers;
using System.Security.Claims;
using System.Security.Cryptography;
using Dapper;
using Microsoft.AspNetCore.Authentication.JwtBearer;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Mvc.Testing;
using Microsoft.AspNetCore.TestHost;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Microsoft.IdentityModel.JsonWebTokens;
using Microsoft.IdentityModel.Protocols.OpenIdConnect;
using Microsoft.IdentityModel.Tokens;
using ModularMonolith.Modules.Users.Features.Authentication;
using Npgsql;
using Xunit;

namespace ModularMonolith.IntegrationTests;

/// <summary>A new installation without demo data gets its first administrator from the configuration.</summary>
public sealed class FirstAdministratorTests(ModularMonolithWebAppFactory factory) : IClassFixture<ModularMonolithWebAppFactory>
{
    private const string Issuer = "https://idp.example.test";
    private const string Audience = "modular-monolith-api";

    [Fact]
    public async Task LocalJwt_CreatesOrPromotesTheConfiguredAccount_OnlyWhileThereIsNoAdministrator()
    {
        const string email = "owner@example.com";
        const string password = "Owner!Passw0rd";

        // Nothing configured: nobody is an administrator.
        await using (WebApplicationFactory<Program> app = Start(string.Empty, string.Empty, out _))
        {
            using HttpClient client = app.CreateClient();
            await RemoveAdministratorsAsync();
            await RegisterAsync(client, "squatter@example.com", "Squatter!Passw0rd");
            await RegisterAsync(client, "ada@example.com", "Ada!Passw0rd");
            Assert.Equal(0, await CountAdministratorsAsync());
        }

        // Somebody else registered the configured email, the account is deactivated, or the password is too weak:
        // no administrator, and the host still starts.
        await AssertRefusedAsync("squatter@example.com", password, "registered with a different password");
        await ExecuteAsync("UPDATE users.users SET is_active = FALSE WHERE email = 'ada@example.com'");
        await AssertRefusedAsync("ada@example.com", "Ada!Passw0rd", "registered with a different password");
        await ExecuteAsync("UPDATE users.users SET is_active = TRUE WHERE email = 'ada@example.com'");
        await AssertRefusedAsync(email, "short", "Password.MinLength");

        // The operator's own account is promoted when the configured password is its password.
        await using (WebApplicationFactory<Program> app = Start(" ADA@example.com ", "Ada!Passw0rd", out _))
        {
            Assert.Equal(["Admin"], (await LoginAsync(app, "ada@example.com", "Ada!Passw0rd")).Roles);
        }

        // With an administrator in place the setting does nothing.
        await using (WebApplicationFactory<Program> app = Start(email, password, out ConcurrentQueue<string> errors))
        {
            using HttpClient client = app.CreateClient();
            Assert.Empty(errors);
            Assert.Equal(1, await CountAdministratorsAsync());
            Assert.Equal(HttpStatusCode.BadRequest, (await client.PostAsJsonAsync("/api/users/login", new { email, password })).StatusCode);
        }

        // On a database without one, the account is created and can use an administrator's endpoint.
        await RemoveAdministratorsAsync();
        await using (WebApplicationFactory<Program> app = Start(email, password, out _))
        {
            AuthTokenResponse owner = await LoginAsync(app, email, password);
            Assert.Equal(("First", "Administrator"), (owner.FirstName, owner.LastName));
            Assert.Equal(HttpStatusCode.OK, await GetAsync(app, "/api/users", owner.AccessToken));
            Assert.Equal(1, await CountAdministratorsAsync());
        }
    }

    [Fact]
    public async Task Oidc_PromotesOrProvisionsTheConfiguredSubject_OnlyWhileThereIsNoAdministrator()
    {
        using RSA rsa = RSA.Create(2048);
        RsaSecurityKey key = new(rsa) { KeyId = "first-admin-tests" };
        const string known = "auth0|known";

        await using (WebApplicationFactory<Program> app = StartOidc(key, firstAdminSubject: string.Empty, autoProvision: true))
        {
            Assert.Equal(HttpStatusCode.OK, await GetAsync(app, "/api/users/me", Token(key, known)));
            Assert.Equal(HttpStatusCode.Forbidden, await GetAsync(app, "/api/users", Token(key, known)));
            Assert.Equal(HttpStatusCode.OK, await GetAsync(app, "/api/users/me", Token(key, "auth0|existing-admin")));
        }

        await RemoveAdministratorsAsync();
        await ExecuteAsync(
            """
            INSERT INTO users.user_roles (user_id, role_name)
            SELECT id, 'Admin' FROM users.users WHERE email = 'existing-admin@example.test'
            """);
        Assert.Equal(1, await CountAdministratorsAsync());
        Assert.Equal(HttpStatusCode.Forbidden, await ListUsersAsFirstAdminAsync(known));
        Assert.Equal(HttpStatusCode.Unauthorized, await ListUsersAsFirstAdminAsync("auth0|brand-new"));
        Assert.Equal(0, await CountUsersAsync("brand-new@example.test"));

        // A deactivated account stays without access.
        await RemoveAdministratorsAsync();
        await ExecuteAsync("UPDATE users.users SET is_active = FALSE WHERE email = 'known@example.test'");
        Assert.Equal(HttpStatusCode.Unauthorized, await ListUsersAsFirstAdminAsync(known));
        Assert.Equal(0, await CountAdministratorsAsync());
        await ExecuteAsync("UPDATE users.users SET is_active = TRUE WHERE email = 'known@example.test'");

        foreach (string subject in new[] { known, "auth0|brand-new" })
        {
            await RemoveAdministratorsAsync();
            Assert.Equal(HttpStatusCode.OK, await ListUsersAsFirstAdminAsync(subject));
            Assert.Equal(1, await CountAdministratorsAsync());
        }

        async Task<HttpStatusCode> ListUsersAsFirstAdminAsync(string subject)
        {
            await using WebApplicationFactory<Program> app = StartOidc(key, subject, autoProvision: false);

            // Another subject is refused as before, also when only its case differs or it carries the operator's email.
            Assert.Equal(HttpStatusCode.Unauthorized, await GetAsync(app, "/api/users/me", Token(key, "auth0|somebody-else")));
            Assert.Equal(HttpStatusCode.Unauthorized, await GetAsync(app, "/api/users/me", Token(key, subject.ToUpperInvariant())));
            return await GetAsync(app, "/api/users", Token(key, subject));
        }
    }

    private WebApplicationFactory<Program> Start(string email, string password, out ConcurrentQueue<string> errors)
    {
        ConcurrentQueue<string> captured = new();
        errors = captured;
        return factory.WithWebHostBuilder(builder =>
        {
            builder.UseSetting("Database:SeedDemoData", "false");
            builder.UseSetting("FirstAdmin:Email", email);
            builder.UseSetting("FirstAdmin:Password", password);
            builder.ConfigureLogging(logging => logging.AddProvider(new ErrorCapture(captured)));
        });
    }

    private async Task AssertRefusedAsync(string email, string password, string reason)
    {
        await using WebApplicationFactory<Program> app = Start(email, password, out ConcurrentQueue<string> errors);
        using HttpClient client = app.CreateClient();
        Assert.Equal(HttpStatusCode.OK, (await client.GetAsync("/health")).StatusCode);

        string error = Assert.Single(errors);
        Assert.StartsWith("The first administrator was not created", error, StringComparison.Ordinal);
        Assert.Contains(reason, error, StringComparison.Ordinal);
        Assert.DoesNotContain(email, error, StringComparison.OrdinalIgnoreCase);
        Assert.DoesNotContain(password, error, StringComparison.Ordinal);
        Assert.Equal(0, await CountAdministratorsAsync());
    }

    private WebApplicationFactory<Program> StartOidc(SecurityKey key, string firstAdminSubject, bool autoProvision) =>
        factory.WithWebHostBuilder(builder =>
        {
            builder.UseSetting("Database:SeedDemoData", "false");
            builder.UseSetting("Authentication:Mode", "Oidc");
            builder.UseSetting("Authentication:Oidc:Authority", Issuer);
            builder.UseSetting("Authentication:Oidc:Audience", Audience);
            builder.UseSetting("Authentication:Oidc:AutoProvisionUsers", autoProvision.ToString());
            builder.UseSetting("FirstAdmin:OidcSubject", firstAdminSubject);

            // The provider's metadata without its server. Everything else about the token is still verified.
            builder.ConfigureTestServices(services => services.Configure<JwtBearerOptions>(
                JwtBearerDefaults.AuthenticationScheme,
                options =>
                {
                    options.Configuration = new OpenIdConnectConfiguration { Issuer = Issuer };
                    options.Configuration.SigningKeys.Add(key);
                }));
        });

    private static string Token(SecurityKey key, string subject) =>
        new JsonWebTokenHandler().CreateToken(new SecurityTokenDescriptor
        {
            Issuer = Issuer,
            Audience = Audience,
            Expires = DateTime.UtcNow.AddMinutes(5),
            Subject = new ClaimsIdentity(
            [
                new Claim("sub", subject),
                new Claim("email", $"{subject.Split('|')[1]}@example.test")
            ]),
            SigningCredentials = new SigningCredentials(key, SecurityAlgorithms.RsaSha256)
        });

    private static async Task<HttpStatusCode> GetAsync(WebApplicationFactory<Program> app, string path, string token)
    {
        using HttpClient client = app.CreateClient();
        client.DefaultRequestHeaders.Authorization = new AuthenticationHeaderValue("Bearer", token);
        return (await client.GetAsync(path)).StatusCode;
    }

    private static async Task RegisterAsync(HttpClient client, string email, string password) =>
        Assert.Equal(HttpStatusCode.Created, (await client.PostAsJsonAsync(
            "/api/users/register", new { email, password, firstName = "Ada", lastName = "Lovelace" })).StatusCode);

    private static async Task<AuthTokenResponse> LoginAsync(WebApplicationFactory<Program> app, string email, string password)
    {
        using HttpClient client = app.CreateClient();
        HttpResponseMessage response = await client.PostAsJsonAsync("/api/users/login", new { email, password });
        response.EnsureSuccessStatusCode();
        return (await response.Content.ReadFromJsonAsync<AuthTokenResponse>())!;
    }

    private Task RemoveAdministratorsAsync() => ExecuteAsync("DELETE FROM users.user_roles WHERE role_name = 'Admin'");

    private async Task ExecuteAsync(string sql)
    {
        await using NpgsqlConnection connection = new(factory.ConnectionString);
        await connection.ExecuteAsync(sql);
    }

    private async Task<int> CountUsersAsync(string email)
    {
        await using NpgsqlConnection connection = new(factory.ConnectionString);
        return await connection.ExecuteScalarAsync<int>("SELECT COUNT(*)::int FROM users.users WHERE email = @email", new { email });
    }

    private async Task<int> CountAdministratorsAsync()
    {
        await using NpgsqlConnection connection = new(factory.ConnectionString);
        return await connection.ExecuteScalarAsync<int>("SELECT COUNT(*)::int FROM users.user_roles WHERE role_name = 'Admin'");
    }

    /// <summary>Collects the errors that the first administrator's setting logs.</summary>
    private sealed class ErrorCapture(ConcurrentQueue<string> errors) : ILoggerProvider, ILogger
    {
        public ILogger CreateLogger(string categoryName) =>
            categoryName == "ModularMonolith.FirstAdmin" ? this : Microsoft.Extensions.Logging.Abstractions.NullLogger.Instance;

        public IDisposable? BeginScope<TState>(TState state)
            where TState : notnull => null;

        public bool IsEnabled(LogLevel logLevel) => logLevel >= LogLevel.Error;

        public void Log<TState>(
            LogLevel logLevel, EventId eventId, TState state, Exception? exception, Func<TState, Exception?, string> formatter)
        {
            if (IsEnabled(logLevel))
            {
                errors.Enqueue(formatter(state, exception));
            }
        }

        public void Dispose()
        {
            // Nothing to release.
        }
    }
}
