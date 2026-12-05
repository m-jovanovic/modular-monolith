using FluentValidation;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Microsoft.EntityFrameworkCore;
using Orbit.Common.Domain;
using Orbit.Common.EventBus;
using Orbit.Common.Outbox;
using Orbit.Common.Web;
using Orbit.Common;
using Orbit.Modules.Catalog.Contracts;
using Orbit.Modules.Catalog.Database;
using Orbit.Modules.Catalog.Domain.Products;

namespace Orbit.Modules.Catalog.Features.Products;

internal sealed class ProductPublishedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<ProductPublishedDomainEvent>
{
    public override async Task Handle(
        ProductPublishedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new ProductPublishedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.ProductId,
                domainEvent.Sku,
                domainEvent.Name,
                domainEvent.UnitPrice,
                domainEvent.Currency,
                domainEvent.InitialStockQuantity,
                domainEvent.ReorderThreshold),
            cancellationToken);
    }
}

public sealed record PublishProductCommand(Guid ProductId);

internal sealed class PublishProductCommandHandler(
    TimeProvider timeProvider,
    IValidator<PublishProductCommand> validator,
    CatalogDbContext dbContext)
{
    public async Task<Result> Handle(PublishProductCommand command, CancellationToken cancellationToken = default)
    {
        if (await validator.ValidateToErrorAsync(command, cancellationToken) is Error validationError)
        {
            return validationError;
        }

        Product? product = await dbContext.Products.SingleOrDefaultAsync(p => p.Id == command.ProductId, cancellationToken);
        if (product is null)
        {
            return Result.Failure(CatalogErrors.ProductNotFound(command.ProductId));
        }

        Result result = product.Publish(timeProvider.GetUtcNow().UtcDateTime);
        if (result.IsFailure)
        {
            return result;
        }

        await dbContext.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

internal sealed class PublishProductCommandValidator : AbstractValidator<PublishProductCommand>
{
    public PublishProductCommandValidator() => RuleFor(c => c.ProductId).NotEmpty();
}

internal static class PublishProductEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/catalog/products/{id:guid}/publish", async (
            Guid id,
            PublishProductCommandHandler handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(new PublishProductCommand(id), cancellationToken);
            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyCatalog)
        .WithTags(Tags.Catalog);
    }
}
