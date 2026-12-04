using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Catalog.Application.Categories.GetCategories;

public sealed record GetCategoriesQuery : IQuery<IReadOnlyCollection<CategoryResponse>>;
