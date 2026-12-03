#!/usr/bin/env bash
set -euo pipefail

if [ $# -lt 1 ]; then
  echo "Usage: ./scripts/new-module.sh <ModuleName> [schema_name] [SolutionPrefix] [--runtime <dotnet|rust|go|typescript|python|java>]"
  exit 1
fi

RUNTIME="dotnet"
POSITIONAL=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --runtime) RUNTIME="$2"; shift 2 ;;
    --runtime=*) RUNTIME="${1#*=}"; shift ;;
    *) POSITIONAL+=("$1"); shift ;;
  esac
done
set -- "${POSITIONAL[@]}"

MODULE_NAME="$1"
SCHEMA_NAME="${2:-$(echo "$MODULE_NAME" | sed -E 's/([a-z0-9])([A-Z])/\1_\2/g' | tr '[:upper:]' '[:lower:]')}"
PREFIX="${3:-Orbit}"

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
if [ "$RUNTIME" != "dotnet" ]; then
  cd "$REPO_ROOT"
  exec dotnet run scripts/PolyglotCli.cs -- scaffold "$MODULE_NAME" "$SCHEMA_NAME" --runtime "$RUNTIME"
fi
MODULE_ROOT="$REPO_ROOT/src/Modules/$MODULE_NAME"

if [ -d "$MODULE_ROOT" ]; then
  echo "Error: Module directory already exists at $MODULE_ROOT" >&2
  exit 1
fi

DOMAIN_PROJ="$PREFIX.Modules.$MODULE_NAME.Domain"
EVENTS_PROJ="$PREFIX.Modules.$MODULE_NAME.IntegrationEvents"
APP_PROJ="$PREFIX.Modules.$MODULE_NAME.Application"
PRES_PROJ="$PREFIX.Modules.$MODULE_NAME.Presentation"
INFRA_PROJ="$PREFIX.Modules.$MODULE_NAME.Infrastructure"

mkdir -p "$MODULE_ROOT/$DOMAIN_PROJ" \
         "$MODULE_ROOT/$EVENTS_PROJ" \
         "$MODULE_ROOT/$APP_PROJ" \
         "$MODULE_ROOT/$PRES_PROJ" \
         "$MODULE_ROOT/$INFRA_PROJ"

cat > "$MODULE_ROOT/$DOMAIN_PROJ/$DOMAIN_PROJ.csproj" <<EOF
<Project Sdk="Microsoft.NET.Sdk">
  <ItemGroup>
    <ProjectReference Include="..\..\..\Common\\$PREFIX.Common.Domain\\$PREFIX.Common.Domain.csproj" />
  </ItemGroup>
</Project>
EOF

cat > "$MODULE_ROOT/$DOMAIN_PROJ/I${MODULE_NAME}UnitOfWork.cs" <<EOF
namespace $DOMAIN_PROJ;

public interface I${MODULE_NAME}UnitOfWork
{
    Task<int> SaveChangesAsync(CancellationToken cancellationToken = default);
}
EOF

cat > "$MODULE_ROOT/$EVENTS_PROJ/$EVENTS_PROJ.csproj" <<EOF
<Project Sdk="Microsoft.NET.Sdk">
  <ItemGroup>
    <ProjectReference Include="..\..\..\Common\\$PREFIX.Common.Application\\$PREFIX.Common.Application.csproj" />
  </ItemGroup>
</Project>
EOF

cat > "$MODULE_ROOT/$APP_PROJ/$APP_PROJ.csproj" <<EOF
<Project Sdk="Microsoft.NET.Sdk">
  <ItemGroup>
    <ProjectReference Include="..\..\..\Common\\$PREFIX.Common.Application\\$PREFIX.Common.Application.csproj" />
    <ProjectReference Include="..\\$DOMAIN_PROJ\\$DOMAIN_PROJ.csproj" />
    <ProjectReference Include="..\\$EVENTS_PROJ\\$EVENTS_PROJ.csproj" />
  </ItemGroup>
</Project>
EOF

cat > "$MODULE_ROOT/$APP_PROJ/AssemblyReference.cs" <<EOF
using System.Reflection;

namespace $APP_PROJ;

public static class AssemblyReference
{
    public static readonly Assembly Assembly = typeof(AssemblyReference).Assembly;
}
EOF

cat > "$MODULE_ROOT/$PRES_PROJ/$PRES_PROJ.csproj" <<EOF
<Project Sdk="Microsoft.NET.Sdk">
  <ItemGroup>
    <ProjectReference Include="..\..\..\Common\\$PREFIX.Common.Presentation\\$PREFIX.Common.Presentation.csproj" />
    <ProjectReference Include="..\\$APP_PROJ\\$APP_PROJ.csproj" />
  </ItemGroup>
</Project>
EOF

cat > "$MODULE_ROOT/$PRES_PROJ/AssemblyReference.cs" <<EOF
using System.Reflection;

namespace $PRES_PROJ;

public static class AssemblyReference
{
    public static readonly Assembly Assembly = typeof(AssemblyReference).Assembly;
}

internal static class Tags
{
    internal const string $MODULE_NAME = "$MODULE_NAME";
}
EOF

cat > "$MODULE_ROOT/$INFRA_PROJ/$INFRA_PROJ.csproj" <<EOF
<Project Sdk="Microsoft.NET.Sdk">
  <ItemGroup>
    <ProjectReference Include="..\..\..\Common\\$PREFIX.Common.Infrastructure\\$PREFIX.Common.Infrastructure.csproj" />
    <ProjectReference Include="..\\$APP_PROJ\\$APP_PROJ.csproj" />
    <ProjectReference Include="..\\$PRES_PROJ\\$PRES_PROJ.csproj" />
  </ItemGroup>
</Project>
EOF

cat > "$MODULE_ROOT/$INFRA_PROJ/${MODULE_NAME}Module.cs" <<EOF
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using $PREFIX.Common.Infrastructure;
using $PREFIX.Common.Infrastructure.Inbox;
using $PREFIX.Common.Infrastructure.Outbox;
using $PREFIX.Common.Infrastructure.Pipeline;
using $PREFIX.Common.Presentation.Endpoints;
using $DOMAIN_PROJ;

namespace $INFRA_PROJ;

public static class Schemas
{
    public const string $MODULE_NAME = "$SCHEMA_NAME";
}

public sealed class ${MODULE_NAME}DbContext(DbContextOptions<${MODULE_NAME}DbContext> options)
    : DbContext(options), I${MODULE_NAME}UnitOfWork
{
    protected override void OnModelCreating(ModelBuilder modelBuilder)
    {
        modelBuilder.HasDefaultSchema(Schemas.$MODULE_NAME);

        modelBuilder.ApplyConfiguration(new OutboxMessageConfiguration());
        modelBuilder.ApplyConfiguration(new OutboxMessageConsumerConfiguration());
        modelBuilder.ApplyConfiguration(new InboxMessageConfiguration());
        modelBuilder.ApplyConfiguration(new InboxMessageConsumerConfiguration());
    }
}

public static class ${MODULE_NAME}Module
{
    public static IServiceCollection Add${MODULE_NAME}Module(
        this IServiceCollection services,
        IConfiguration configuration)
    {
        services.AddModuleApplication(Application.AssemblyReference.Assembly);
        services.AddEndpoints(Presentation.AssemblyReference.Assembly);

        services.AddModuleDatabase<${MODULE_NAME}DbContext>(
            configuration,
            moduleName: "$MODULE_NAME",
            schemaName: Schemas.$MODULE_NAME,
            domainAssembly: typeof(I${MODULE_NAME}UnitOfWork).Assembly);

        services.AddScoped<I${MODULE_NAME}UnitOfWork>(sp => sp.GetRequiredService<${MODULE_NAME}DbContext>());

        return services;
    }
}
EOF

echo "Scaffolded module '$MODULE_NAME' with schema '$SCHEMA_NAME' at $MODULE_ROOT"
echo "Next steps: see .agents/skills/scaffold-module/SKILL.md to register in Orbit.slnx, Orbit.Api, Migrations, and ArchitectureTests."
