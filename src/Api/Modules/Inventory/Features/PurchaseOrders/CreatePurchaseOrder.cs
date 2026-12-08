using FluentValidation;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;
using ModularMonolith.Modules.Inventory.Database;
using ModularMonolith.Modules.Inventory.Domain.PurchaseOrders;
using ModularMonolith.Modules.Inventory.Domain.Stock;

namespace ModularMonolith.Modules.Inventory.Features.PurchaseOrders;

public sealed record CreatePurchaseOrderCommand(Guid ProductId, string Supplier, int Quantity);

internal sealed class CreatePurchaseOrderCommandHandler(
    TimeProvider clock,
    IValidator<CreatePurchaseOrderCommand> validator,
    InventoryDbContext dbContext)
{
    public async Task<Result<Guid>> Handle(CreatePurchaseOrderCommand command, CancellationToken cancellationToken = default)
    {
        if (await validator.ValidateToErrorAsync(command, cancellationToken) is Error validationError)
        {
            return validationError;
        }

        return await dbContext.RunInTransactionAsync(() => CreateAsync(command, cancellationToken), cancellationToken);
    }

    private async Task<Result<Guid>> CreateAsync(CreatePurchaseOrderCommand command, CancellationToken cancellationToken)
    {
        var locked = await dbContext.GetStockItemsForUpdateAsync([command.ProductId], cancellationToken);
        if (!locked.TryGetValue(command.ProductId, out StockItem? item))
        {
            return InventoryErrors.StockItemNotFound(command.ProductId);
        }

        if (item.IsDiscontinued)
        {
            return PurchaseOrderErrors.Discontinued;
        }

        Result<PurchaseOrder> result = PurchaseOrder.Open(item.ProductId, command.Supplier, command.Quantity, clock.GetUtcNow().UtcDateTime);
        if (result is not PurchaseOrder order)
        {
            return result.Error;
        }

        dbContext.PurchaseOrders.Add(order);
        await dbContext.SaveChangesAsync(cancellationToken);
        return order.Id;
    }
}

internal sealed class CreatePurchaseOrderCommandValidator : AbstractValidator<CreatePurchaseOrderCommand>
{
    public CreatePurchaseOrderCommandValidator()
    {
        RuleFor(c => c.ProductId).NotEmpty();
        RuleFor(c => c.Supplier)
            .Must(supplier => !string.IsNullOrWhiteSpace(supplier))
            .WithErrorCode(ValidationRules.NotEmpty)
            .WithMessage("Supplier is required.")
            .Must(PurchaseOrder.IsValidSupplier)
            .WithErrorCode(ValidationRules.MaxLength)
            .WithMessage($"Supplier must be at most {PurchaseOrder.SupplierMaxLength} characters.");
        RuleFor(c => c.Quantity).InclusiveBetween(1, PurchaseOrder.MaxQuantity);
    }
}

internal static class CreatePurchaseOrderEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/inventory/purchase-orders", async (
            Request request,
            CreatePurchaseOrderCommandHandler handler,
            CancellationToken cancellationToken) =>
        {
            Result<Guid> result = await handler.Handle(
                new CreatePurchaseOrderCommand(request.ProductId, request.Supplier?.Trim() ?? string.Empty, request.Quantity), cancellationToken);
            return result.Match(id => Results.Created("/api/inventory/purchase-orders", new { purchaseOrderId = id }), ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyInventory)
        .WithTags(Tags.Inventory);
    }

    internal sealed record Request(Guid ProductId, string? Supplier, int Quantity);
}
