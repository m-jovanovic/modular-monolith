using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Catalog.Application.Categories.CreateCategory;

public sealed record CreateCategoryCommand(string Slug, string Name, string Description) : ICommand<Guid>;
