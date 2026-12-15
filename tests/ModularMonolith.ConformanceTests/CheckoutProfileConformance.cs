using System.Net;
using System.Net.Http.Json;
using System.Text.Json;
using Dapper;
using Npgsql;
using Xunit;

namespace ModularMonolith.ConformanceTests;

/// <summary>
/// Every profile Users accepts can check out: a first and last name of 100 characters each make a 201-character
/// customer name ("first last"), which the order snapshot and the shipment's recipient must hold.
/// </summary>
public sealed partial class PolyglotRuntimeConformanceTests
{
    private static async Task VerifyLongCustomerNameCheckoutAsync(
        string runtime,
        Uri baseUri,
        HttpClient anonClient,
        NpgsqlConnection db)
    {
        string firstName = new('F', 100);
        string lastName = new('L', 100);
        string email = $"longname-{Guid.NewGuid():N}"[..20] + "@example.com";
        using (HttpResponseMessage registered = await anonClient.PostAsJsonAsync("/api/users/register",
            new { email, password = "Demo!LongName123", firstName, lastName }))
        {
            Assert.Equal(HttpStatusCode.Created, registered.StatusCode);
        }

        await WaitForOutboxAndBusIdleAsync(anonClient, db);
        using HttpClient customer = await CreateAuthenticatedClientAsync(baseUri, email, "Demo!LongName123");
        using JsonDocument products = JsonDocument.Parse(await anonClient.GetStringAsync("/api/catalog/products?pageSize=100&status=Active"));
        Guid productId = products.RootElement.GetProperty("items").EnumerateArray()
            .Where(p => p.GetProperty("currency").GetString() == "USD")
            .Select(p => p.GetProperty("id").GetGuid())
            .Last();

        string expectedName = $"{firstName} {lastName}";
        foreach (string? recipientName in new[] { "Short Recipient", null })
        {
            using HttpResponseMessage placed = await customer.PostAsJsonAsync("/api/orders", new
            {
                recipientName,
                shippingStreet = "1 Long Name Rd",
                shippingCity = "Austin",
                shippingCountry = "USA",
                shippingPostalCode = "78701",
                items = new[] { new { productId, quantity = 1 } }
            });
            string body = await placed.Content.ReadAsStringAsync();
            Assert.True(placed.StatusCode == HttpStatusCode.Created,
                $"[{runtime}] A customer with 100-character names must be able to order (recipient '{recipientName}'), got {(int)placed.StatusCode}: {body}");
            Guid orderId = JsonElement.Parse(body).GetProperty("orderId").GetGuid();
            Assert.Equal(expectedName, (await customer.GetFromJsonAsync<OrderDto>($"/api/orders/{orderId}"))!.CustomerName);

            await WaitForOutboxAndBusIdleAsync(anonClient, db);
            string? recipient = await db.ExecuteScalarAsync<string?>(
                "SELECT recipient_name FROM shipments.shipments WHERE order_id = @orderId", new { orderId });
            if (recipient is not null)
            {
                Assert.Equal(recipientName ?? expectedName, recipient);
            }
        }
    }
}
