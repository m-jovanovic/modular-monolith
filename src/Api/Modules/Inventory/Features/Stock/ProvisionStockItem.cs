using FluentValidation;
using Microsoft.EntityFrameworkCore;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Catalog.Contracts;
using ModularMonolith.Modules.Inventory.Database;
using ModularMonolith.Modules.Inventory.Domain.Stock;

namespace ModularMonolith.Modules.Inventory.Features.Stock;

public sealed record ProvisionStockItemCommand(
    Guid ProductId,
    string Sku,
    string ProductName,
    int InitialQuantity,
    int ReorderThreshold);

internal sealed class ProvisionStockItemCommandHandler(
    TimeProvider timeProvider,
    IValidator<ProvisionStockItemCommand> validator,
    InventoryDbContext dbContext)
{
    public async Task<Result> Handle(
        ProvisionStockItemCommand command,
        CancellationToken cancellationToken = default)
    {
        if (await validator.ValidateToErrorAsync(command, cancellationToken) is Error validationError)
        {
            return validationError;
        }

        StockItem? existing = await dbContext.StockItems.SingleOrDefaultAsync(s => s.ProductId == command.ProductId, cancellationToken);
        if (existing is not null)
        {
            return Result.Success();
        }

        (StockItem item, StockMovement? initialMovement) = StockItem.Provision(
            command.ProductId,
            command.Sku,
            command.ProductName,
            command.InitialQuantity,
            command.ReorderThreshold,
            timeProvider.GetUtcNow().UtcDateTime);

        dbContext.StockItems.Add(item);
        if (initialMovement is not null)
        {
            dbContext.StockMovements.Add(initialMovement);
        }

        await dbContext.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

internal sealed class ProvisionStockItemCommandValidator : AbstractValidator<ProvisionStockItemCommand>
{
    public ProvisionStockItemCommandValidator()
    {
        RuleFor(c => c.ProductId).NotEmpty();
        RuleFor(c => c.Sku).NotEmpty();
        RuleFor(c => c.ProductName).NotEmpty();
        RuleFor(c => c.InitialQuantity).GreaterThanOrEqualTo(0);
        RuleFor(c => c.ReorderThreshold).GreaterThanOrEqualTo(0);
    }
}

internal sealed class ProductPublishedIntegrationEventHandler(
    ProvisionStockItemCommandHandler handler)
    : IntegrationEventHandler<ProductPublishedIntegrationEvent>
{
    public override async Task Handle(
        ProductPublishedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new ProvisionStockItemCommand(
                integrationEvent.ProductId,
                integrationEvent.Sku,
                integrationEvent.Name,
                integrationEvent.InitialStockQuantity,
                integrationEvent.ReorderThreshold),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new AppException(nameof(ProvisionStockItemCommand), result.Error);
        }
    }
}
