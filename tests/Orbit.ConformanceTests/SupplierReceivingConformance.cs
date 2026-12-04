using System.Net;
using System.Net.Http.Json;
using Xunit;

namespace Orbit.ConformanceTests;

public sealed partial class PolyglotRuntimeConformanceTests
{
    private const string PurchaseOrdersPath = "/api/inventory/purchase-orders";
    private const string SupplierReceiptReference = "Delivery 71";

    private static async Task<PurchaseOrderDto> VerifySupplierReceivingAsync(Uri baseUri, HttpClient anonClient)
    {
        using HttpClient warehouse = await CreateAuthenticatedClientAsync(baseUri, "warehouse@orbit.io", "Orbit!Warehouse123");
        using HttpClient buyer = await CreateAuthenticatedClientAsync(baseUri, "buyer@orbit.io", "Orbit!Buyer123");
        StockItemDto[] inventory = (await anonClient.GetFromJsonAsync<StockItemDto[]>("/api/inventory/stock"))!;
        StockItemDto item = Assert.Single(inventory, s => s.Sku == "EDG-NPU-MINI");
        Assert.Equal(HttpStatusCode.Unauthorized, (await anonClient.GetAsync(PurchaseOrdersPath)).StatusCode);
        Assert.Equal(HttpStatusCode.Forbidden, (await buyer.GetAsync(PurchaseOrdersPath)).StatusCode);
        var payload = new { item.ProductId, supplier = "Northline", quantity = 7 };
        Assert.Equal(HttpStatusCode.Forbidden, (await buyer.PostAsJsonAsync(PurchaseOrdersPath, payload)).StatusCode);
        Assert.Equal(HttpStatusCode.NotFound, (await warehouse.PostAsJsonAsync(PurchaseOrdersPath,
            new { productId = Guid.NewGuid(), supplier = "Northline", quantity = 7 })).StatusCode);
        Guid missing = Guid.NewGuid();
        Assert.Equal(HttpStatusCode.NotFound, await ReceiveAsync(warehouse, missing, 1, "Unknown order"));
        Assert.Equal(HttpStatusCode.NotFound, await CancelSupplierOrderAsync(warehouse, missing));

        string supplier = new string('A', 119) + "\U0001F4E6";
        Guid first = await CreateSupplierOrderAsync(warehouse, item.ProductId, $" {supplier} ", 7);
        PurchaseOrderDto opened = await ReadSupplierOrderAsync(warehouse, first);
        Assert.Equal("Open", opened.Status);
        Assert.Equal(item.ProductId, opened.ProductId);
        Assert.Equal(item.Sku, opened.Sku);
        Assert.False(string.IsNullOrWhiteSpace(opened.ProductName));
        Assert.Equal(supplier, opened.Supplier);
        Assert.Equal(7, opened.OrderedQuantity);
        Assert.Equal(0, opened.ReceivedQuantity);
        Assert.NotEqual(default, opened.CreatedAtUtc);
        Assert.Equal(HttpStatusCode.Forbidden, await ReceiveAsync(buyer, first, 3, "Delivery 71"));
        Assert.Equal(HttpStatusCode.Forbidden, await CancelSupplierOrderAsync(buyer, first));

        HttpStatusCode[] duplicates = await Task.WhenAll(
            ReceiveAsync(warehouse, first, 3, SupplierReceiptReference),
            ReceiveAsync(warehouse, first, 3, SupplierReceiptReference));
        Assert.All(duplicates, status => Assert.Equal(HttpStatusCode.NoContent, status));

        PurchaseOrderDto partial = await ReadSupplierOrderAsync(warehouse, first);
        Assert.Equal("PartiallyReceived", partial.Status);
        Assert.Equal(3, partial.ReceivedQuantity);
        Assert.True(partial.UpdatedAtUtc >= opened.CreatedAtUtc);
        Assert.Equal(HttpStatusCode.Conflict, await ReceiveAsync(warehouse, first, 2, SupplierReceiptReference));
        Assert.Equal(HttpStatusCode.Conflict, await ReceiveAsync(warehouse, first, 5, "Too many units"));
        Assert.Equal(HttpStatusCode.NoContent, await CancelSupplierOrderAsync(warehouse, first));
        Assert.Equal(HttpStatusCode.NoContent, await CancelSupplierOrderAsync(warehouse, first));
        Assert.Equal(HttpStatusCode.NoContent, await ReceiveAsync(warehouse, first, 3, SupplierReceiptReference));
        Assert.Equal(HttpStatusCode.Conflict, await ReceiveAsync(warehouse, first, 1, "After cancellation"));
        PurchaseOrderDto cancelled = await ReadSupplierOrderAsync(warehouse, first);
        Assert.Equal("Cancelled", cancelled.Status);
        Assert.Equal(3, cancelled.ReceivedQuantity);

        Guid second = await CreateSupplierOrderAsync(warehouse, item.ProductId, "Northline", 2);
        HttpStatusCode[] competing = await Task.WhenAll(
            ReceiveAsync(warehouse, second, 2, "Truck A"),
            ReceiveAsync(warehouse, second, 2, "Truck B"));
        Assert.Single(competing, status => status == HttpStatusCode.NoContent);
        Assert.Single(competing, status => status == HttpStatusCode.Conflict);
        PurchaseOrderDto completed = await ReadSupplierOrderAsync(warehouse, second);
        Assert.Equal("Received", completed.Status);
        Assert.Equal(2, completed.ReceivedQuantity);
        Assert.Equal(HttpStatusCode.Conflict, await CancelSupplierOrderAsync(warehouse, second));

        StockItemDto finalStock = (await anonClient.GetFromJsonAsync<StockItemDto>($"/api/inventory/stock/{item.ProductId}"))!;
        Assert.Equal(item.QuantityOnHand + 5, finalStock.QuantityOnHand);
        Assert.Equal(item.QuantityReserved, finalStock.QuantityReserved);
        StockMovementDto[] movements = (await warehouse.GetFromJsonAsync<StockMovementDto[]>(
            $"/api/inventory/movements?productId={item.ProductId}"))!;
        Assert.Single(movements, m => m.Reference == SupplierReceiptReference && m.QuantityDelta == 3 && m.MovementType == "Restock");
        Assert.Single(movements, m => m.Reference is "Truck A" or "Truck B" && m.QuantityDelta == 2 && m.MovementType == "Restock");
        return cancelled;
    }

    private static async Task<Guid> CreateSupplierOrderAsync(HttpClient warehouse, Guid productId, string supplier, int quantity)
    {
        using HttpResponseMessage created = await warehouse.PostAsJsonAsync(PurchaseOrdersPath,
            new { productId, supplier, quantity });
        Assert.Equal(HttpStatusCode.Created, created.StatusCode);
        return (await created.Content.ReadFromJsonAsync<CreatedPurchaseOrderDto>())!.PurchaseOrderId;
    }

    private static async Task<HttpStatusCode> ReceiveAsync(HttpClient client, Guid id, int quantity, string reference)
    {
        using HttpResponseMessage response = await client.PostAsJsonAsync($"{PurchaseOrdersPath}/{id}/receive",
            new { quantity, receiptReference = reference });
        return response.StatusCode;
    }

    private static async Task<HttpStatusCode> CancelSupplierOrderAsync(HttpClient client, Guid id)
    {
        using HttpResponseMessage response = await client.PostAsync($"{PurchaseOrdersPath}/{id}/cancel", null);
        return response.StatusCode;
    }

    private static async Task<PurchaseOrderDto> ReadSupplierOrderAsync(HttpClient warehouse, Guid id) =>
        Assert.Single((await warehouse.GetFromJsonAsync<PurchaseOrderDto[]>(PurchaseOrdersPath))!, po => po.Id == id);

    private sealed record CreatedPurchaseOrderDto(Guid PurchaseOrderId);

    private sealed record PurchaseOrderDto(
        Guid Id, Guid ProductId, string Sku, string ProductName, string Supplier,
        int OrderedQuantity, int ReceivedQuantity, string Status, DateTimeOffset CreatedAtUtc, DateTimeOffset UpdatedAtUtc);

    private sealed record StockMovementDto(string MovementType, int QuantityDelta, string Reference);
}
