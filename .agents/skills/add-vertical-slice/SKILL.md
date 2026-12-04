---
name: add-vertical-slice
description: >-
  Implements a complete feature vertical slice (DDD Aggregate behavior, EF Core Command +
  FluentValidation, Dapper Query scoped to the module schema, and Minimal API IEndpoint)
  following Evently coding conventions. Use this skill when adding or modifying business
  features, commands, queries, or HTTP endpoints inside an existing module.
---

# Implement a Feature Vertical Slice

Read [slice-templates.md](./references/slice-templates.md) for exact C# templates matching all `SonarAnalyzer.CSharp` and `Orbit.ArchitectureTests` rules, and read [polyglot-adapters.md](../polyglot-adapters.md) when implementing the slice in `runtimes/{rust,go,typescript,python,java}/`.

## Steps

1. **Domain Layer (`Orbit.Modules.<Module>.Domain`)**:
   - Keep entities `public sealed class <Aggregate> : Entity` with a `private` parameterless constructor.
   - Add domain behavior methods returning `Result` or `Result<T>` using typed static errors on `<Module>Errors` (`Error.Problem`, `Error.NotFound`, `Error.Conflict`).
   - Record state changes for downstream workflows via `Raise(new <Fact>DomainEvent(...))` (`public sealed record *DomainEvent : DomainEvent`).
   - Add repository methods to `I<Aggregate>Repository` only when needed for aggregate hydration/persistence.

2. **Application Layer — Commands (`Orbit.Modules.<Module>.Application/<FeatureGroup>/<Action>/`)**:
   - Place every use case in its own folder grouped under a higher-level feature folder (e.g., `Categories/CreateCategory/`, `Products/PublishProduct/`, `Authentication/RegisterUser/`), with separate files per type. Never dump multiple use cases into a single monolithic file.
   - Define `public sealed record <Action>Command(...) : ICommand` (or `ICommand<TResponse>`) in `<Action>Command.cs`.
   - Define `internal sealed class <Action>CommandValidator : AbstractValidator<<Action>Command>` in `<Action>CommandValidator.cs`. (`AddModuleApplication` registers and runs validators automatically before handlers.)
   - Define `internal sealed class <Action>CommandHandler(...) : ICommandHandler<<Action>Command, TResponse>` in `<Action>CommandHandler.cs` using repositories + `I<Module>UnitOfWork.SaveChangesAsync(cancellationToken)`.
   - Co-locate any related `<Fact>DomainEventHandler.cs` or inbound `<Fact>IntegrationEventHandler.cs` in the same use-case folder.

3. **Application Layer — Queries (`Orbit.Modules.<Module>.Application/<FeatureGroup>/<QueryName>/`)**:
   - Place the query, handler, and response DTO in their own folder under the feature group (e.g., `Products/GetProductById/GetProductByIdQuery.cs`, `GetProductByIdQueryHandler.cs`, `ProductResponse.cs`).
   - Define `public sealed record Get<Resource>Query(...) : IQuery<<Resource>Response>`.
   - Define `internal sealed class Get<Resource>QueryHandler(IDbConnectionFactory dbConnectionFactory) : IQueryHandler<...>`.
   - Write Dapper SQL explicitly prefixed with `<module_schema>.<table>` (`SELECT ... FROM catalog.products p`). **Never** omit the schema prefix and **never** reference `public.` or another module's schema.

4. **Presentation Layer (`Orbit.Modules.<Module>.Presentation/<FeatureGroup>/<Action>Endpoint.cs`)**:
   - Mirror the Application feature-group folders (`Categories/`, `Products/`, `Authentication/`, etc.) with one endpoint file per use case.
   - Define `internal sealed class <Action>Endpoint : IEndpoint`.
   - Inject `ICommandHandler<...>` or `IQueryHandler<...>` directly into the Minimal API route delegate.
   - Apply `.RequirePermission(Permissions.<Code>)` (or `.AllowAnonymous()` for public endpoints) and `.WithTags(Tags.<Module>)`.
   - Map results uniformly using `result.Match(Results.Ok, ApiResults.Problem)` or `Results.NoContent`.

5. **Infrastructure Layer (`Orbit.Modules.<Module>.Infrastructure`)**:
   - If new entities or properties were added, update `IEntityTypeConfiguration<T>` (`snake_case` is applied automatically; configure string `HasMaxLength`, `decimal` `HasPrecision(18, 2)`, enums `.HasConversion<string>()`, and `builder.Property<uint>("xmin").IsRowVersion()` on contended aggregates) and run `../database-migrations/SKILL.md`.

## Validation

1. Run `dotnet build Orbit.slnx --no-restore` (must finish with **0 warnings**).
2. Run `dotnet test tests/Orbit.ArchitectureTests/Orbit.ArchitectureTests.csproj --no-build` to confirm handler/endpoint/entity visibility, naming, and SQL schema rules pass.
3. Add a unit test in `tests/Orbit.UnitTests` (for domain rules) or an HTTP integration test in `tests/Orbit.IntegrationTests`.
