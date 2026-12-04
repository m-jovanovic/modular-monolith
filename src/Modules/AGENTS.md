# Module Implementation Rules (`src/Modules/`)

Every module inside `src/Modules/<ModuleName>/` enforces identical Clean Architecture boundaries verified automatically by `Orbit.ArchitectureTests`.

## Layer Rules

- **`*.Domain`**:
  - Depends ONLY on `Orbit.Common.Domain`.
  - All `Entity` subclasses MUST be `public sealed`, define a `private` parameterless constructor, mutate state through intention-revealing methods returning `Result` / `Result<T>`, expose collections as `IReadOnlyCollection<T>`, and raise `sealed record *DomainEvent : DomainEvent`.
- **`*.IntegrationEvents` / `*.PublicApi`**:
  - Pure contract assemblies containing immutable `sealed record *IntegrationEvent : IntegrationEvent` or minimal synchronous `I*PublicApi` interfaces + primitive/record DTOs. Zero dependencies on internal module layers.
- **`*.Application`**:
  - Depends ONLY on its own `*.Domain`, `*.IntegrationEvents`, `Orbit.Common.Application`, and approved peer `*.IntegrationEvents` / `*.PublicApi` assemblies.
  - Organize strictly by **Vertical Slice Architecture (VSA)**: `<FeatureGroup>/<UseCase>/` with separate files per type (`*Command.cs`, `*CommandValidator.cs`, `*CommandHandler.cs`, `*Query.cs`, `*QueryHandler.cs`, `*Response.cs`, `*DomainEventHandler.cs`, `*IntegrationEventHandler.cs`). Never combine multiple use cases into a single file.
  - Commands (`public sealed record *Command`) and Queries (`public sealed record *Query`) are handled by `internal sealed *CommandHandler` and `internal sealed *QueryHandler`.
  - Validators (`internal sealed *Validator : AbstractValidator<TCommand>`) run automatically via `ValidationCommandHandlerDecorator`.
  - Every Dapper query MUST qualify every table with the module's own schema (`SELECT ... FROM <module_schema>.<table>`). Cross-schema SQL or unqualified table names fail `SchemaPerModuleTests`.
- **`*.Presentation`**:
  - Depends ONLY on `*.Application` and `Orbit.Common.Presentation`.
  - Mirror the Application `<FeatureGroup>/` folders with one `*Endpoint.cs` file per use case.
  - Endpoints implement `IEndpoint`, are `internal sealed *Endpoint`, apply `.RequirePermission(...)` or `.AllowAnonymous()`, and convert failures with `result.Match(..., ApiResults.Problem)`.
- **`*.Infrastructure`**:
  - Referenced ONLY by `Orbit.Api`.
  - Contains `public static class Schemas`, `public sealed class <Module>DbContext` calling `modelBuilder.HasDefaultSchema(Schemas.<Module>)` + Outbox/Inbox configurations, EF Core `Database/Migrations`, repositories (`internal sealed`), and `public static class <Module>Module` (`Add<Module>Module`).
  - Subscribe inbound integration events exclusively via `services.AddIdempotentIntegrationEventHandler<TEvent, THandler, <Module>DbContext>("<consumer_schema>.<kebab-topic>")`.
