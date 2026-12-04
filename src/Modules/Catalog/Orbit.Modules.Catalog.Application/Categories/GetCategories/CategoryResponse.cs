namespace Orbit.Modules.Catalog.Application.Categories.GetCategories;

public sealed record CategoryResponse(
    Guid Id,
    string Slug,
    string Name,
    string Description,
    int ProductCount,
    DateTime CreatedAtUtc);
