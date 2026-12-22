using System.Net;
using System.Net.Http.Json;
using System.Text.Json;
using Dapper;
using Npgsql;
using Xunit;

namespace ModularMonolith.ConformanceTests;

public sealed partial class PolyglotRuntimeConformanceTests
{
    private const string FailedOutboxPath = "/api/system/outbox/failed";

    /// <summary>
    /// A registration whose event used up its attempts: the account exists, the Orders customer does not. An operator
    /// finds the event and retries it, and the customer appears.
    /// </summary>
    private static async Task VerifyFailedEventRecoveryAsync(
        string runtime, Uri baseUri, HttpClient anonClient, NpgsqlConnection db)
    {
        string email = $"parked-{Guid.NewGuid():N}@example.com";
        using HttpResponseMessage registration = await anonClient.PostAsJsonAsync("/api/users/register",
            new { email, password = "Demo!Parked123", firstName = "Parked", lastName = "Event" });
        Assert.Equal(HttpStatusCode.Created, registration.StatusCode);
        Guid userId = (await registration.Content.ReadFromJsonAsync<CreatedUserDto>())!.UserId;
        await WaitForOutboxAndBusIdleAsync(anonClient, db);

        Guid eventId = await db.QuerySingleAsync<Guid>("""
            SELECT id FROM users.outbox_messages
            WHERE type = 'UserRegisteredDomainEvent.v1' AND content ->> 'userId' = @UserId
            """, new { UserId = userId.ToString() });
        await ParkRegistrationEventAsync(db, eventId, userId);

        using HttpClient warehouse = await CreateAuthenticatedClientAsync(baseUri, "warehouse@example.com", "Demo!Warehouse123");
        using HttpClient admin = await CreateAuthenticatedClientAsync(baseUri, "admin@example.com", "Demo!Admin123");
        JsonElement[] failed = (await warehouse.GetFromJsonAsync<JsonElement[]>(FailedOutboxPath))!;
        JsonElement parked = Assert.Single(failed, m => m.GetProperty("id").GetGuid() == eventId);
        Assert.Equal("Users", parked.GetProperty("module").GetString());
        Assert.Equal("UserRegisteredDomainEvent.v1", parked.GetProperty("type").GetString());
        Assert.Equal(1000, parked.GetProperty("attempts").GetInt32());
        Assert.True(parked.GetProperty("isParked").GetBoolean(), $"[{runtime}] The message must be listed as parked.");
        Assert.Equal(JsonValueKind.Null, parked.GetProperty("nextAttemptOnUtc").ValueKind);
        Assert.Equal("Simulated outage", parked.GetProperty("error").GetString());

        Assert.Equal(HttpStatusCode.NotFound, await RetryAsync("Billing", eventId));
        Assert.Equal(HttpStatusCode.NotFound, await RetryAsync("Orders", eventId));
        Assert.Equal(HttpStatusCode.NotFound, await RetryAsync("Users", Guid.NewGuid()));
        Assert.Equal(HttpStatusCode.NoContent, await RetryAsync("users", eventId));
        await WaitForOutboxAndBusIdleAsync(anonClient, db);

        Assert.Equal(email, await db.QuerySingleOrDefaultAsync<string>(
            "SELECT email FROM orders.customers WHERE id = @UserId", new { UserId = userId }));
        failed = (await warehouse.GetFromJsonAsync<JsonElement[]>(FailedOutboxPath))!;
        Assert.DoesNotContain(failed, m => m.GetProperty("id").GetGuid() == eventId);
        Assert.Equal(HttpStatusCode.NotFound, await RetryAsync("Users", eventId));

        using HttpResponseMessage unknown = await admin.PostAsync(
            "/api/system/event-bus/subscriptions/orders.unknown/redrive", null);
        Assert.Equal(HttpStatusCode.NotFound, unknown.StatusCode);
        using HttpResponseMessage redrive = await admin.PostAsync(
            "/api/system/event-bus/subscriptions/orders.user-registered/redrive", null);
        Assert.Equal(HttpStatusCode.OK, redrive.StatusCode);
        Assert.Equal(0, (await redrive.Content.ReadFromJsonAsync<JsonElement>()).GetProperty("moved").GetInt32());

        async Task<HttpStatusCode> RetryAsync(string module, Guid id)
        {
            using HttpResponseMessage response = await admin.PostAsync($"/api/system/outbox/{module}/{id}/retry", null);
            return response.StatusCode;
        }
    }

    /// <summary>Puts the database in the state an outage leaves behind: no customer, no trace of a delivery, no attempts left.</summary>
    private static async Task ParkRegistrationEventAsync(NpgsqlConnection db, Guid eventId, Guid userId)
    {
        await using NpgsqlTransaction tx = await db.BeginTransactionAsync();
        await db.ExecuteAsync("""
            DELETE FROM orders.customers WHERE id = @UserId;
            DELETE FROM orders.inbox_message_consumers WHERE inbox_message_id = @EventId;
            DELETE FROM users.outbox_message_consumers WHERE outbox_message_id = @EventId;
            UPDATE users.outbox_messages
            SET processed_on_utc = NULL, attempt_count = 1000, error = 'Simulated outage'
            WHERE id = @EventId;
            """, new { EventId = eventId, UserId = userId }, tx);
        await tx.CommitAsync();
    }
}
