using FluentValidation;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Common.Outbox;
using ModularMonolith.Common.Web;
using ModularMonolith.Modules.Inventory.Contracts;
using ModularMonolith.Modules.Inventory.Database;
using ModularMonolith.Modules.Inventory.Domain.Stock;

namespace ModularMonolith.Modules.Inventory.Features.Stock;

public sealed record AdjustStockCommand(
    Guid ProductId,
    int QuantityDelta,
    int? ReorderThreshold,
    string Reason);

internal sealed class AdjustStockCommandHandler(
    TimeProvider timeProvider,
    IValidator<AdjustStockCommand> validator,
    InventoryDb db)
{
    public async Task<Result> Handle(AdjustStockCommand command, CancellationToken cancellationToken = default)
    {
        if (await validator.ValidateToErrorAsync(command, cancellationToken) is Error validationError)
        {
            return validationError;
        }

        return await db.ChangeStockAsync(
            command.ProductId,
            item => item.Adjust(
                command.QuantityDelta,
                command.ReorderThreshold,
                command.Reason,
                timeProvider.GetUtcNow().UtcDateTime),
            cancellationToken);
    }
}

internal sealed class AdjustStockCommandValidator : AbstractValidator<AdjustStockCommand>
{
    public AdjustStockCommandValidator()
    {
        RuleFor(c => c.ProductId).NotEmpty();
        RuleFor(c => c.Reason).NotEmpty().MaxCodePoints(250);
    }
}

internal static class AdjustStockEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPut("api/inventory/stock/{productId:guid}/adjust", async (
            Guid productId,
            Request request,
            AdjustStockCommandHandler handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(
                new AdjustStockCommand(productId, request.QuantityDelta, request.ReorderThreshold, request.Reason),
                cancellationToken);

            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .Produces(StatusCodes.Status204NoContent)
        .RequirePermission(Permissions.ModifyInventory)
        .WithTags(Tags.Inventory);
    }

    internal sealed record Request(int QuantityDelta, int? ReorderThreshold, string Reason);
}

internal sealed class LowStockDetectedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<LowStockDetectedDomainEvent>
{
    public override async Task Handle(
        LowStockDetectedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new LowStockDetectedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.ProductId,
                domainEvent.Sku,
                domainEvent.ProductName,
                domainEvent.AvailableQuantity,
                domainEvent.ReorderThreshold),
            cancellationToken);
    }
}
